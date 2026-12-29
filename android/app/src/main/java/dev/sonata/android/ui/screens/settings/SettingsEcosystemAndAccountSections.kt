/*
 * Scrobbling, Discord Rich Presence, Account & Updates,
 * and single-choice selection subpages for Sonata Settings.
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.screens.settings

import android.content.Intent
import android.provider.DocumentsContract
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.BuildConfig
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.AudioQualityTier
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.DownloadQualityTier
import dev.sonata.android.data.DownloadStorageLocation
import dev.sonata.android.data.PlayerBackdropMode
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.ThemeMode
import dev.sonata.android.data.VideoDownloadQuality
import dev.sonata.android.discord.DiscordActivityType
import dev.sonata.android.discord.DiscordRpcStatus
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.contrastingForegroundFor
import dev.sonata.android.ui.i18n.EcosystemStrings
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.screens.DeezerMarkGlyph
import dev.sonata.android.ui.screens.QobuzMarkGlyph
import dev.sonata.android.ui.screens.TidalMarkGlyph
import dev.sonata.android.ui.screens.YouTubeMusicMarkGlyph
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.viewmodel.ScrobbleConnectionStatus
import dev.sonata.android.viewmodel.displayName
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidCatalogProvider
import uniffi.sonata_android.AndroidLastFmConfig
import uniffi.sonata_android.AndroidListenBrainzConfig
import uniffi.sonata_android.AndroidProviderAccountStatus
import uniffi.sonata_android.AndroidScrobbleConfig
import uniffi.sonata_android.AndroidUpdateInfo
import java.util.Locale

internal fun discordStatusLabel(status: DiscordRpcStatus, strings: SonataStrings): String = when (status) {
    DiscordRpcStatus.Disconnected -> strings.discordStatusDisconnected
    DiscordRpcStatus.Connecting -> strings.discordStatusConnecting
    is DiscordRpcStatus.Connected ->
        status.username?.takeIf { it.isNotBlank() }?.let { strings.discordStatusConnectedAs(it) }
            ?: strings.discordStatusConnected
    DiscordRpcStatus.Reconnecting -> strings.discordStatusReconnecting
    DiscordRpcStatus.AuthFailed -> strings.discordStatusAuthFailed
    is DiscordRpcStatus.Error ->
        status.message.takeIf { it.isNotBlank() }?.let { strings.discordStatusError(it) }
            ?: strings.discordStatusConnectionFailed
}

internal fun discordActivityTypeLabel(type: DiscordActivityType, strings: SonataStrings): String = when (type) {
    DiscordActivityType.LISTENING -> strings.discordActivityListening
    DiscordActivityType.PLAYING -> strings.discordActivityPlaying
    DiscordActivityType.WATCHING -> strings.discordActivityWatching
    DiscordActivityType.COMPETING -> strings.discordActivityCompeting
}

@Composable
private fun ScrobbleStatusRow(
    status: ScrobbleConnectionStatus,
    enabled: Boolean,
    hasCredentials: Boolean,
    fallbackUsername: String,
    idleFallbackText: String,
    eco: EcosystemStrings,
    secondaryText: Color,
) {
    val errorColor = MaterialTheme.colorScheme.error
    val successColor = LocalLunariaColors.current.success
    val (label, color, isChecking) = when (status) {
        ScrobbleConnectionStatus.Checking -> Triple(eco.scrobbleTesting, secondaryText, true)
        is ScrobbleConnectionStatus.Connected -> Triple(
            eco.scrobbleStatusConnected(status.username.ifBlank { fallbackUsername }),
            successColor,
            false,
        )
        is ScrobbleConnectionStatus.Error -> Triple(
            "${eco.scrobbleErrorPrefix}${status.message}",
            errorColor,
            false,
        )
        ScrobbleConnectionStatus.Idle -> Triple(
            if (enabled && hasCredentials) eco.scrobbleNotVerified else idleFallbackText,
            secondaryText,
            false,
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isChecking) {
            CircularProgressIndicator(
                color = secondaryText,
                strokeWidth = 2.dp,
                modifier = Modifier.size(12.dp),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (status is ScrobbleConnectionStatus.Idle && !(enabled && hasCredentials)) {
                            secondaryText.copy(alpha = 0.5f)
                        } else {
                            color
                        },
                    ),
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = color,
        )
    }
}

@Composable
internal fun ScrobblingCategoryContent(
    eco: EcosystemStrings,
    scrobbleConfig: AndroidScrobbleConfig,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onSaveScrobbleConfig: (AndroidScrobbleConfig) -> Unit,
    lastFmStatus: ScrobbleConnectionStatus = ScrobbleConnectionStatus.Idle,
    listenBrainzStatus: ScrobbleConnectionStatus = ScrobbleConnectionStatus.Idle,
    onTestLastFm: (apiKey: String, apiSecret: String, sessionKey: String, username: String) -> Unit = { _, _, _, _ -> },
    onTestListenBrainz: (token: String, username: String) -> Unit = { _, _ -> },
) {
    val strings = LocalSonataStrings.current
    var lfmEnabled by remember(scrobbleConfig.lastfm) { mutableStateOf(scrobbleConfig.lastfm.enabled) }
    var lfmUser by remember(scrobbleConfig.lastfm) { mutableStateOf(scrobbleConfig.lastfm.username) }
    var lfmApiKey by remember(scrobbleConfig.lastfm) { mutableStateOf(scrobbleConfig.lastfm.apiKey) }
    var lfmApiSecret by remember(scrobbleConfig.lastfm) { mutableStateOf(scrobbleConfig.lastfm.apiSecret) }
    var lfmSessionKey by remember(scrobbleConfig.lastfm) { mutableStateOf(scrobbleConfig.lastfm.sessionKey) }

    var lbEnabled by remember(scrobbleConfig.listenbrainz) { mutableStateOf(scrobbleConfig.listenbrainz.enabled) }
    var lbUser by remember(scrobbleConfig.listenbrainz) { mutableStateOf(scrobbleConfig.listenbrainz.username) }
    var lbToken by remember(scrobbleConfig.listenbrainz) { mutableStateOf(scrobbleConfig.listenbrainz.token) }

    val saveCurrent: () -> Unit = {
        onSaveScrobbleConfig(
            AndroidScrobbleConfig(
                lastfm = AndroidLastFmConfig(
                    enabled = lfmEnabled,
                    apiKey = lfmApiKey.trim(),
                    apiSecret = lfmApiSecret.trim(),
                    sessionKey = lfmSessionKey.trim(),
                    username = lfmUser.trim(),
                ),
                listenbrainz = AndroidListenBrainzConfig(
                    enabled = lbEnabled,
                    token = lbToken.trim(),
                    username = lbUser.trim(),
                ),
            ),
        )
    }

    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = eco.lastFmTitle,
        footer = eco.scrobbleThresholdHint,
        secondaryText = secondaryText,
    ) {
        SettingsSwitchRow(
            title = eco.lastFmTitle,
            subtitle = eco.lastFmDescription,
            checked = lfmEnabled,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onCheckedChange = { checked ->
                lfmEnabled = checked
                onSaveScrobbleConfig(
                    scrobbleConfig.copy(
                        lastfm = AndroidLastFmConfig(
                            enabled = checked,
                            apiKey = lfmApiKey.trim(),
                            apiSecret = lfmApiSecret.trim(),
                            sessionKey = lfmSessionKey.trim(),
                            username = lfmUser.trim(),
                        ),
                    ),
                )
            },
        )
        addRow(dividerStart = ROW_INSET) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ROW_INSET, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ScrobbleStatusRow(
                    status = lastFmStatus,
                    enabled = lfmEnabled,
                    hasCredentials = lfmApiKey.isNotBlank(),
                    fallbackUsername = lfmUser.ifBlank { eco.lastFmTitle },
                    idleFallbackText = eco.scrobbleStatusNotSignedIn,
                    eco = eco,
                    secondaryText = secondaryText,
                )
                OutlinedTextField(
                    value = lfmUser,
                    onValueChange = { lfmUser = it },
                    label = { Text(eco.scrobbleUsernameLabel) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = lfmApiKey,
                    onValueChange = { lfmApiKey = it },
                    label = { Text(eco.scrobbleApiKeyLabel) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = lfmApiSecret,
                    onValueChange = { lfmApiSecret = it },
                    label = { Text(eco.scrobbleApiSecretLabel) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = lfmSessionKey,
                    onValueChange = { lfmSessionKey = it },
                    label = { Text(eco.scrobbleSessionKeyLabel) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val lfmChecking = lastFmStatus is ScrobbleConnectionStatus.Checking
                    OutlinedButton(
                        onClick = {
                            onTestLastFm(
                                lfmApiKey.trim(),
                                lfmApiSecret.trim(),
                                lfmSessionKey.trim(),
                                lfmUser.trim(),
                            )
                        },
                        enabled = !lfmChecking,
                    ) {
                        Text(if (lfmChecking) eco.scrobbleTesting else eco.scrobbleTestConnection)
                    }
                    Button(
                        onClick = saveCurrent,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = accentTint,
                            contentColor = contrastingForegroundFor(accentTint),
                        ),
                    ) {
                        Text(strings.save)
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = eco.listenBrainzTitle,
        footer = eco.listenBrainzDescription,
        secondaryText = secondaryText,
    ) {
        SettingsSwitchRow(
            title = eco.listenBrainzTitle,
            subtitle = null,
            checked = lbEnabled,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onCheckedChange = { checked ->
                lbEnabled = checked
                onSaveScrobbleConfig(
                    scrobbleConfig.copy(
                        listenbrainz = AndroidListenBrainzConfig(
                            enabled = checked,
                            token = lbToken.trim(),
                            username = lbUser.trim(),
                        ),
                    ),
                )
            },
        )
        addRow(dividerStart = ROW_INSET) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ROW_INSET, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ScrobbleStatusRow(
                    status = listenBrainzStatus,
                    enabled = lbEnabled,
                    hasCredentials = lbToken.isNotBlank(),
                    fallbackUsername = lbUser.ifBlank { eco.listenBrainzTitle },
                    idleFallbackText = eco.scrobbleStatusNotSignedIn,
                    eco = eco,
                    secondaryText = secondaryText,
                )
                OutlinedTextField(
                    value = lbUser,
                    onValueChange = { lbUser = it },
                    label = { Text(eco.scrobbleUsernameLabel) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = lbToken,
                    onValueChange = { lbToken = it },
                    label = { Text(eco.listenBrainzTokenHint) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val lbChecking = listenBrainzStatus is ScrobbleConnectionStatus.Checking
                    OutlinedButton(
                        onClick = {
                            onTestListenBrainz(lbToken.trim(), lbUser.trim())
                        },
                        enabled = !lbChecking,
                    ) {
                        Text(if (lbChecking) eco.scrobbleTesting else eco.scrobbleTestConnection)
                    }
                    Button(
                        onClick = saveCurrent,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = accentTint,
                            contentColor = contrastingForegroundFor(accentTint),
                        ),
                    ) {
                        Text(strings.save)
                    }
                }
            }
        }
    }
}

@Composable
internal fun DiscordCategoryContent(
    settings: SonataSettingsState,
    discordConnected: Boolean,
    discordStatus: DiscordRpcStatus,
    search: SettingsSearchMatcher,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onOpenChoice: (SettingsChoiceKind) -> Unit,
    onRequestSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onReconnect: () -> Unit,
) {
    val strings = LocalSonataStrings.current

    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrDiscordAccount,
        secondaryText = secondaryText,
    ) {
        val statusText = discordStatusLabel(discordStatus, strings)
        val destructiveColor = LocalLunariaColors.current.destructive
        val successColor = LocalLunariaColors.current.success
        val statusColor = when (discordStatus) {
            is DiscordRpcStatus.Connected -> successColor
            DiscordRpcStatus.AuthFailed, is DiscordRpcStatus.Error -> destructiveColor
            else -> secondaryText
        }
        addRow(dividerStart = ROW_INSET) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .padding(horizontal = ROW_INSET, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = strings.discordStatusLabel,
                        style = MaterialTheme.typography.bodyLarge,
                        color = primaryText,
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = statusColor,
                    )
                }
            }
        }
        if (discordConnected && discordStatus != DiscordRpcStatus.AuthFailed) {
            if (settings.discordRpcEnabled) {
                SettingsActionRow(
                    title = strings.discordReconnect,
                    titleColor = primaryText,
                    secondaryText = secondaryText,
                    onClick = onReconnect,
                )
            }
            SettingsActionRow(
                title = strings.discordSignOutAction,
                subtitle = strings.discordSignOutDesc,
                titleColor = destructiveColor,
                secondaryText = secondaryText,
                onClick = onSignOut,
            )
        } else {
            SettingsActionRow(
                title = strings.discordSignInAction,
                subtitle = strings.discordSignInActionDesc,
                titleColor = primaryText,
                secondaryText = secondaryText,
                onClick = onRequestSignIn,
            )
            if (discordConnected) {
                SettingsActionRow(
                    title = strings.discordSignOutAction,
                    subtitle = strings.discordSignOutDesc,
                    titleColor = destructiveColor,
                    secondaryText = secondaryText,
                    onClick = onSignOut,
                )
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrDiscordPresence,
        secondaryText = secondaryText,
    ) {
        if (search.matches(strings.catDiscord, strings.discordEnableRpc, strings.discordEnableRpcDesc, "RPC")) {
            SettingsSwitchRow(
                title = strings.discordEnableRpc,
                subtitle = strings.discordEnableRpcDesc,
                checked = settings.discordRpcEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(discordRpcEnabled = enabled) }
                },
            )
        }
        addRow(dividerStart = ROW_INSET) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .padding(horizontal = ROW_INSET, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = secondaryText,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = strings.discordSimpleSummaryTitle,
                        style = MaterialTheme.typography.bodyLarge,
                        color = primaryText,
                    )
                    Text(
                        text = strings.discordSimpleSummaryDesc,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                    )
                }
            }
        }
    }
}

@Composable
internal fun StreamingPlatformsSwitcherSection(
    signedIn: Boolean,
    accountProfile: AndroidAccountProfile?,
    activeProvider: AndroidCatalogProvider,
    providerAccounts: List<AndroidProviderAccountStatus>,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onSelectProvider: (AndroidCatalogProvider) -> Unit,
    onSignInProvider: (AndroidCatalogProvider) -> Unit,
    onSignOutProvider: (AndroidCatalogProvider) -> Unit,
) {
    val strings = LocalSonataStrings.current
    val tokens = LocalLunariaColors.current
    val accountByProvider = remember(providerAccounts) {
        providerAccounts.associateBy { it.provider }
    }
    val activeStatus = accountByProvider[activeProvider]
    val activeConnected = activeStatus?.signedIn ?: signedIn
    val activeProfile = activeStatus?.profile ?: if (activeConnected) accountProfile else null
    val tileShape = remember { RoundedCornerShape(14.dp) }
    val inactiveTileBg = primaryText.copy(alpha = if (tokens.isDark) 0.06f else 0.04f)

    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.streamingPlatformsTitle,
        footer = strings.streamingPlatformsSubtitle,
        secondaryText = secondaryText,
    ) {
        addRow(dividerStart = ROW_INSET) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    AndroidCatalogProvider.YOU_TUBE_MUSIC to "YTM",
                    AndroidCatalogProvider.TIDAL to "Tidal",
                    AndroidCatalogProvider.QOBUZ to "Qobuz",
                    AndroidCatalogProvider.DEEZER to "Deezer",
                ).forEach { (provider, shortLabel) ->
                    val isActive = activeProvider == provider
                    val isConnected = accountByProvider[provider]?.signedIn ?: (isActive && signedIn)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(tileShape)
                            .background(
                                if (isActive) accentTint.copy(alpha = if (tokens.isDark) 0.18f else 0.14f)
                                else inactiveTileBg,
                            )
                            .border(
                                width = if (isActive) 1.dp else 0.5.dp,
                                color = if (isActive) accentTint.copy(alpha = 0.72f) else dividerColor.copy(alpha = 0.7f),
                                shape = tileShape,
                            )
                            .clickable {
                                if (isConnected) {
                                    onSelectProvider(provider)
                                } else {
                                    onSignInProvider(provider)
                                }
                            }
                            .padding(horizontal = 6.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        when (provider) {
                            AndroidCatalogProvider.YOU_TUBE_MUSIC ->
                                YouTubeMusicMarkGlyph(modifier = Modifier.size(22.dp))
                            AndroidCatalogProvider.TIDAL ->
                                TidalMarkGlyph(modifier = Modifier.size(22.dp))
                            AndroidCatalogProvider.QOBUZ ->
                                QobuzMarkGlyph(modifier = Modifier.size(22.dp))
                            AndroidCatalogProvider.DEEZER ->
                                DeezerMarkGlyph(modifier = Modifier.size(22.dp))
                        }
                        Text(
                            text = shortLabel,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = primaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = when {
                                isActive && isConnected -> strings.providerStatusActive
                                isConnected -> strings.providerStatusSwitch
                                else -> strings.providerStatusSignIn
                            },
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.5.sp,
                                fontWeight = if (isActive && isConnected) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (isActive && isConnected) accentTint else secondaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        val activeSubtitle = when {
            activeConnected -> activeProfile?.name?.ifBlank { strings.providerStatusConnected }
                ?: strings.providerStatusConnected
            else -> strings.notSignedInStatus
        }
        SettingsRow(
            icon = SonataIcons.Person,
            title = activeProvider.displayName(),
            subtitle = activeSubtitle,
            value = if (activeConnected) strings.signOut else strings.signIn,
            avatarUrl = if (activeConnected) activeProfile?.avatarUrl else null,
            primaryText = primaryText,
            secondaryText = secondaryText,
            showChevron = false,
            onClick = {
                if (activeConnected) onSignOutProvider(activeProvider) else onSignInProvider(activeProvider)
            },
        )
    }
}

@Composable
internal fun AccountCategoryContent(
    signedIn: Boolean,
    accountProfile: AndroidAccountProfile?,
    installedVersionName: String,
    updateInfo: AndroidUpdateInfo?,
    checkingUpdates: Boolean,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onCheckForUpdates: () -> Unit,
    onDownloadUpdate: () -> Unit,
    activeProvider: AndroidCatalogProvider = AndroidCatalogProvider.YOU_TUBE_MUSIC,
    providerAccounts: List<AndroidProviderAccountStatus> = emptyList(),
    onSelectProvider: (AndroidCatalogProvider) -> Unit = {},
    onSignInProvider: (AndroidCatalogProvider) -> Unit = { onSignIn() },
    onSignOutProvider: (AndroidCatalogProvider) -> Unit = { onSignOut() },
) {
    val strings = LocalSonataStrings.current
    val byProvider = remember(providerAccounts) { providerAccounts.associateBy { it.provider } }
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrStreamingAccounts,
        secondaryText = secondaryText,
    ) {
        listOf(
            AndroidCatalogProvider.YOU_TUBE_MUSIC,
            AndroidCatalogProvider.TIDAL,
            AndroidCatalogProvider.QOBUZ,
            AndroidCatalogProvider.DEEZER,
        ).forEach { provider ->
            val status = byProvider[provider]
            val isConnected = status?.signedIn ?: (provider == activeProvider && signedIn)
            val isActive = provider == activeProvider
            val prof = status?.profile ?: if (isActive) accountProfile else null
            val subtitleText = when {
                isConnected && isActive -> "${prof?.name?.ifBlank { strings.connectedStatus } ?: strings.connectedStatus} · ${strings.providerActiveTag}"
                isConnected -> prof?.name?.ifBlank { strings.connectedStatus } ?: strings.connectedStatus
                else -> strings.notSignedInStatus
            }
            SettingsRow(
                icon = SonataIcons.Person,
                title = provider.displayName(),
                subtitle = subtitleText,
                value = when {
                    isConnected && isActive -> strings.signOut
                    isConnected -> strings.providerUseAction
                    else -> strings.signIn
                },
                avatarUrl = if (isConnected) prof?.avatarUrl else null,
                primaryText = primaryText,
                secondaryText = secondaryText,
                showChevron = false,
                onClick = {
                    when {
                        !isConnected -> onSignInProvider(provider)
                        !isActive -> onSelectProvider(provider)
                        else -> onSignOutProvider(provider)
                    }
                },
            )
        }
    }

    Spacer(Modifier.height(14.dp))

    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrAboutUpdates,
        secondaryText = secondaryText,
    ) {
        SettingsRow(
            icon = SonataIcons.Sparkles,
            title = strings.sonataVersion,
            value = "$installedVersionName · ${BuildConfig.SONATA_FLAVOR.uppercase(Locale.ROOT)}",
            primaryText = primaryText,
            secondaryText = secondaryText,
            showChevron = false,
            onClick = null,
        )
        if (updateInfo?.updateAvailable == true) {
            SettingsActionRow(
                title = strings.downloadUpdateVersion(updateInfo.latestVersion),
                subtitle = strings.openReleaseApk,
                titleColor = primaryText,
                secondaryText = secondaryText,
                onClick = onDownloadUpdate,
            )
        } else {
            addRow(dividerStart = ROW_INSET) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !checkingUpdates, onClick = onCheckForUpdates)
                        .padding(horizontal = ROW_INSET, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (checkingUpdates) strings.checkingForUpdates else strings.checkForUpdates,
                            style = MaterialTheme.typography.bodyLarge,
                            color = primaryText,
                        )
                        Text(
                            text = strings.compareGithubReleases,
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryText,
                        )
                    }
                    if (checkingUpdates) {
                        CircularProgressIndicator(
                            color = primaryText,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsChoicePage(
    kind: SettingsChoiceKind,
    settings: SonataSettingsState,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onSelectDownloadStorage: (DownloadStorageLocation) -> Unit = {},
    onPickDownloadFolder: () -> Unit = {},
    onSelectDone: () -> Unit,
) {
    val strings = LocalSonataStrings.current
    val choiceTitle = kind.localizedTitle(strings)
    SettingsPageTitle(title = choiceTitle, color = primaryText)

    when (kind) {
        SettingsChoiceKind.STREAMING_QUALITY -> {
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                footer = strings.footerStreamingQuality,
                secondaryText = secondaryText,
            ) {
                AudioQualityTier.entries.forEach { tier ->
                    SettingsChoiceRow(
                        title = audioQualityLabel(tier, strings),
                        subtitle = audioQualityDetail(tier, strings),
                        selected = settings.audioQuality == tier,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        accentTint = accentTint,
                        onClick = {
                            onUpdateSettings {
                                it.copy(
                                    audioQuality = tier,
                                    preferHighQuality = tier == AudioQualityTier.LOSSLESS || tier == AudioQualityTier.HIGH,
                                )
                            }
                            onSelectDone()
                        },
                    )
                }
            }
        }

        SettingsChoiceKind.DOWNLOAD_QUALITY -> {
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                header = strings.hdrOrderedHighestToSmallest,
                footer = strings.footerDownloadQuality,
                secondaryText = secondaryText,
            ) {
                DownloadQualityTier.entries.forEach { tier ->
                    SettingsChoiceRow(
                        title = downloadQualityShortLabel(tier, strings),
                        subtitle = downloadQualityDetail(tier, strings),
                        badge = downloadQualitySize(tier, strings),
                        selected = settings.downloadQuality == tier,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        accentTint = accentTint,
                        onClick = {
                            onUpdateSettings { it.copy(downloadQuality = tier) }
                            onSelectDone()
                        },
                    )
                }
            }
        }

        SettingsChoiceKind.VIDEO_DOWNLOAD_QUALITY -> {
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                header = strings.hdrOrderedHighestToSmallest,
                footer = strings.footerVideoDownloads,
                secondaryText = secondaryText,
            ) {
                VideoDownloadQuality.entries.forEach { quality ->
                    SettingsChoiceRow(
                        title = videoDownloadQualityTitle(quality, strings),
                        subtitle = videoDownloadQualityDesc(quality, strings),
                        badge = videoDownloadQualitySize(quality, strings),
                        selected = settings.videoDownloadQuality == quality,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        accentTint = accentTint,
                        onClick = {
                            onUpdateSettings { it.copy(videoDownloadQuality = quality) }
                            onSelectDone()
                        },
                    )
                }
            }
        }

        SettingsChoiceKind.DOWNLOAD_STORAGE -> {
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                footer = strings.footerStorageLocation,
                secondaryText = secondaryText,
            ) {
                DownloadStorageLocation.entries.forEach { loc ->
                    SettingsChoiceRow(
                        title = downloadStorageShortLabel(loc, strings),
                        subtitle = downloadStorageDetail(loc, strings),
                        selected = settings.downloadStorageLocation == loc,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        accentTint = accentTint,
                        onClick = {
                            onSelectDownloadStorage(loc)
                            if (loc == DownloadStorageLocation.INTERNAL) {
                                onSelectDone()
                            }
                        },
                    )
                }
                if (settings.downloadStorageLocation == DownloadStorageLocation.EXTERNAL) {
                    SettingsActionRow(
                        title = setDownloadFolderLabel(settings.appLanguage),
                        subtitle = settings.downloadFolderRelativePath.ifBlank { "Music/Sonata" },
                        titleColor = accentTint,
                        secondaryText = secondaryText,
                        onClick = onPickDownloadFolder,
                    )
                }
            }
        }

        SettingsChoiceKind.APP_LANGUAGE -> {
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                footer = strings.appLanguageDesc,
                secondaryText = secondaryText,
            ) {
                AppLanguage.entries.forEach { lang ->
                    SettingsChoiceRow(
                        title = appLanguageLabel(lang, strings),
                        subtitle = appLanguageDescription(lang, strings),
                        selected = settings.appLanguage == lang,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        accentTint = accentTint,
                        onClick = {
                            onUpdateSettings { it.copy(appLanguage = lang) }
                            onSelectDone()
                        },
                    )
                }
            }
        }

        SettingsChoiceKind.DESIGN_THEME -> {
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                footer = strings.footerAppearanceTheme,
                secondaryText = secondaryText,
            ) {
                ThemeMode.entries.forEach { mode ->
                    val label = when (mode) {
                        ThemeMode.SYSTEM -> strings.themeModeSystem
                        ThemeMode.LIGHT -> strings.themeModeLight
                        ThemeMode.DARK -> strings.themeModeDark
                    }
                    SettingsChoiceRow(
                        title = label,
                        subtitle = strings.themeBasicDesc,
                        selected = settings.themeMode == mode,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        accentTint = accentTint,
                        onClick = {
                            onUpdateSettings { it.copy(designTheme = DesignTheme.BASIC, themeMode = mode) }
                            onSelectDone()
                        },
                    )
                }
            }
        }

        SettingsChoiceKind.PLAYER_BACKDROP -> {
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                secondaryText = secondaryText,
            ) {
                PlayerBackdropMode.entries.forEach { mode ->
                    SettingsChoiceRow(
                        title = backdropLabel(mode, strings),
                        subtitle = backdropDetail(mode, strings),
                        selected = settings.playerBackdropMode == mode,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        accentTint = accentTint,
                        onClick = {
                            onUpdateSettings { it.copy(playerBackdropMode = mode) }
                            onSelectDone()
                        },
                    )
                }
            }
        }

        SettingsChoiceKind.LYRICS_LANGUAGE -> {
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                secondaryText = secondaryText,
            ) {
                TranslationLangs.forEach { (code, _) ->
                    val effectiveCode = if (code == dev.sonata.android.data.SonataPreferences.LYRICS_TRANSLATION_LANG_AUTO) {
                        settings.effectiveLyricsTranslationLang()
                    } else {
                        code
                    }
                    SettingsChoiceRow(
                        title = strings.translationLangName(code),
                        subtitle = if (code == dev.sonata.android.data.SonataPreferences.LYRICS_TRANSLATION_LANG_AUTO) {
                            "${strings.translationLangName(effectiveCode)} (${effectiveCode.uppercase(Locale.US)})"
                        } else {
                            code.uppercase(Locale.US)
                        },
                        selected = settings.lyricsTranslationLang == code,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        accentTint = accentTint,
                        onClick = {
                            onUpdateSettings { it.copy(lyricsTranslationLang = code) }
                            onSelectDone()
                        },
                    )
                }
            }
        }

        SettingsChoiceKind.DISCORD_ACTIVITY_TYPE -> {
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                secondaryText = secondaryText,
            ) {
                DiscordActivityType.entries.forEach { activityType ->
                    SettingsChoiceRow(
                        title = discordActivityTypeLabel(activityType, strings),
                        selected = settings.discordActivityType == activityType,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        accentTint = accentTint,
                        onClick = {
                            onUpdateSettings { it.copy(discordActivityType = activityType) }
                            onSelectDone()
                        },
                    )
                }
            }
        }
    }
}

private fun setDownloadFolderLabel(appLanguage: AppLanguage): String {
    val lang = when (appLanguage) {
        AppLanguage.TURKISH -> "tr"
        AppLanguage.RUSSIAN -> "ru"
        AppLanguage.ENGLISH -> "en"
        else -> Locale.getDefault().language
    }
    return when {
        lang.startsWith("tr", ignoreCase = true) -> "Klasör ayarla"
        lang.startsWith("ru", ignoreCase = true) -> "Выбрать папку"
        else -> "Set folder"
    }
}
