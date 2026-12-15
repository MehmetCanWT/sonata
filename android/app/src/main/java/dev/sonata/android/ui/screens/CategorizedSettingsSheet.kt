/*
 * Monochrome Inset-Grouped Settings Screen for Sonata Android.
 *
 * Implements an iOS-inspired pure monochrome inset-grouped settings hierarchy
 * consistent across all design themes (pure black/white canvas, neutral surface
 * cards, hairline inset dividers, and green iOS switches):
 * - Root screen with large "Settings" display title, live search across all
 *   categories, pinned Account & Audio Quality groups, and drill-down categories.
 * - Full working subpages for Downloads (quality tiers with MB/song estimates,
 *   Include JioSaavn, Internal/External storage selector, live usage card),
 *   Playback, Content Preferences, Appearance & Lyrics, Performance, Storage,
 *   Your Data, Miscellaneous, and Account & Updates.
 */
package dev.sonata.android.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sonata.android.AudioOutputDeviceInfo
import dev.sonata.android.PlaybackAudioBridge
import dev.sonata.android.connect.ConnectUiState
import dev.sonata.android.data.LocalAudioTrack
import dev.sonata.android.data.SmartSyncStatus
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataPlatformBridgeHolder
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.discord.DiscordConsentWarningDialog
import dev.sonata.android.discord.DiscordLoginScreen
import dev.sonata.android.discord.DiscordRpcStatus
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataSectionDivider
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.ecosystemStrings
import dev.sonata.android.ui.i18n.resolveWearStrings
import dev.sonata.android.ui.i18n.sourcesStrings
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.screens.settings.AccountCategoryContent
import dev.sonata.android.ui.screens.settings.AppearanceCategoryContent
import dev.sonata.android.ui.screens.settings.ConnectCategoryContent
import dev.sonata.android.ui.screens.settings.ContentPreferencesCategoryContent
import dev.sonata.android.ui.screens.settings.DiscordCategoryContent
import dev.sonata.android.ui.screens.settings.DownloadsCategoryContent
import dev.sonata.android.ui.screens.settings.ExtensionsCategoryContent
import dev.sonata.android.ui.screens.settings.extensionsStrings
import dev.sonata.android.ui.screens.settings.MiscellaneousCategoryContent
import dev.sonata.android.ui.screens.settings.PerformanceCategoryContent
import dev.sonata.android.ui.screens.settings.PlaybackCategoryContent
import dev.sonata.android.ui.screens.settings.ScrobblingCategoryContent
import dev.sonata.android.ui.screens.settings.SettingsActionRow
import dev.sonata.android.ui.screens.settings.SettingsChoiceKind
import dev.sonata.android.ui.screens.settings.SettingsChoicePage
import dev.sonata.android.ui.screens.settings.SettingsGroup
import dev.sonata.android.ui.screens.settings.SettingsPageTitle
import dev.sonata.android.ui.screens.settings.SettingsRoute
import dev.sonata.android.ui.screens.settings.SettingsRow
import dev.sonata.android.ui.screens.settings.SettingsSearchField
import dev.sonata.android.ui.screens.settings.SettingsSearchMatcher
import dev.sonata.android.ui.screens.settings.StorageCategoryContent
import dev.sonata.android.ui.screens.settings.StreamingPlatformsSwitcherSection
import dev.sonata.android.ui.screens.settings.YourDataCategoryContent
import dev.sonata.android.ui.screens.settings.appLanguageLabel
import dev.sonata.android.ui.screens.settings.audioQualityShortLabel
import dev.sonata.android.ui.screens.settings.formatStorageBytes
import dev.sonata.android.ui.screens.settings.localizedTitle
import dev.sonata.android.ui.theme.LocalLunariaColors
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidAutomixModelsStatus
import uniffi.sonata_android.AndroidLastFmConfig
import uniffi.sonata_android.AndroidListenBrainzConfig
import uniffi.sonata_android.AndroidScrobbleConfig
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidUpdateInfo

private val WatchIcon: ImageVector = ImageVector.Builder(
    name = "Watch",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 2.0f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ) {
        moveTo(9f, 2f); lineTo(15f, 2f)
        moveTo(9f, 22f); lineTo(15f, 22f)
        moveTo(9.5f, 2f); lineTo(9f, 6f)
        moveTo(14.5f, 2f); lineTo(15f, 6f)
        moveTo(9.5f, 22f); lineTo(9f, 18f)
        moveTo(14.5f, 22f); lineTo(15f, 18f)
        moveTo(8f, 6f); lineTo(16f, 6f)
        quadTo(18f, 6f, 18f, 8f); lineTo(18f, 16f)
        quadTo(18f, 18f, 16f, 18f); lineTo(8f, 18f)
        quadTo(6f, 18f, 6f, 16f); lineTo(6f, 8f)
        quadTo(6f, 6f, 8f, 6f)
        moveTo(12f, 9f); lineTo(12f, 12f); lineTo(14.2f, 13.5f)
    }
}.build()

enum class SettingsCategory(
    val icon: ImageVector,
) {
    APPEARANCE(SonataIcons.Sparkles),
    PLAYBACK(SonataIcons.Play),
    SOURCES(SonataIcons.Folder),
    EXTENSIONS(SonataIcons.Sparkles),
    DOWNLOADS(SonataIcons.Download),
    INTEGRATIONS(SonataIcons.Wifi),
    DATA_UPDATES(SonataIcons.Settings),
    WEAR_OS(WatchIcon),
}

/**
 * Full-screen monochrome grouped Settings experience for Sonata Android.
 */
@Composable
fun SonataSettingsScreen(
    settings: SonataSettingsState,
    signedIn: Boolean,
    accountProfile: AndroidAccountProfile?,
    supports120Hz: Boolean,
    statusMessage: String,
    updateInfo: AndroidUpdateInfo?,
    checkingUpdates: Boolean,
    installedVersionName: String,
    downloadStorageStats: SonataDownloadManager.DownloadStorageStats = SonataDownloadManager.DownloadStorageStats(
        trackCount = 0,
        downloadedBytes = 0L,
        availableBytes = 0L,
        totalBytes = 0L,
        locationLabel = "",
    ),
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    activeProvider: uniffi.sonata_android.AndroidCatalogProvider = uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC,
    providerAccounts: List<uniffi.sonata_android.AndroidProviderAccountStatus> = emptyList(),
    onSelectProvider: (uniffi.sonata_android.AndroidCatalogProvider) -> Unit = {},
    onSignInProvider: (uniffi.sonata_android.AndroidCatalogProvider) -> Unit = { onSignIn() },
    onSignOutProvider: (uniffi.sonata_android.AndroidCatalogProvider) -> Unit = { onSignOut() },
    onClearMediaCache: () -> Unit,
    onClearImageCache: () -> Unit = {},
    onClearAllDownloads: () -> Unit = {},
    onCheckForUpdates: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    discordConnected: Boolean = false,
    discordStatus: DiscordRpcStatus = DiscordRpcStatus.Disconnected,
    onSaveDiscordToken: (String) -> Unit = {},
    onClearDiscordToken: () -> Unit = {},
    onReconnectDiscord: () -> Unit = {},
    serverCount: Int = 0,
    enabledServerCount: Int = 0,
    onOpenServers: () -> Unit = {},
    localTrackCount: Int = 0,
    localPermissionGranted: Boolean = true,
    servers: List<AndroidServerProfile> = emptyList(),
    serverDiagnostics: Map<String, ServerDiagnosticState> = emptyMap(),
    onRequestLocalPermission: () -> Unit = {},
    onRescanLocalMusic: () -> Unit = {},
    onProbeServerHealth: (String) -> Unit = {},
    onRunServerSpeedTest: (String) -> Unit = {},
    onRescanServer: (String) -> Unit = {},
    onOpenServer: (String?) -> Unit = { onOpenServers() },
    scrobbleConfig: AndroidScrobbleConfig = AndroidScrobbleConfig(
        lastfm = AndroidLastFmConfig(false, "", "", "", ""),
        listenbrainz = AndroidListenBrainzConfig(false, "", ""),
    ),
    onSaveScrobbleConfig: (AndroidScrobbleConfig) -> Unit = {},
    connectState: ConnectUiState = ConnectUiState(),
    onOpenConnect: () -> Unit = {},
    statsSummary: AndroidStatsSummary? = null,
    onOpenStats: () -> Unit = {},
    localTracks: List<LocalAudioTrack> = emptyList(),
    onPlayLocalTrack: (AndroidTrack, List<AndroidTrack>) -> Unit = { _, _ -> },
    localAvailableFolders: List<String> = emptyList(),
    onToggleExcludeNonMusic: (Boolean) -> Unit = {},
    onToggleLocalMusicFolder: (String) -> Unit = {},
    onAddLocalMusicFolder: () -> Unit = {},
    onClearLocalMusicFolders: () -> Unit = {},
    activeOutputDevice: AudioOutputDeviceInfo = PlaybackAudioBridge.activeOutputDevice.value,
    smartSyncStatus: SmartSyncStatus = SmartSyncStatus(),
    onTriggerSmartSync: () -> Unit = {},
    onCancelSmartSync: () -> Unit = {},
    losslessUpgradeStatus: dev.sonata.android.data.LosslessUpgradeStatus = dev.sonata.android.data.LosslessUpgradeStatus(),
    onUpdateDownloadsToFlac: () -> Unit = {},
    automixModelsStatus: AndroidAutomixModelsStatus? = null,
    onDownloadAutomixModels: () -> Unit = {},
    onDeleteAutomixModels: () -> Unit = {},
    onOpenEqualizerStudio: () -> Unit = {},
    onOpenAudioPipeline: () -> Unit = {},
    onOpenWatchSync: (() -> Unit)? = null,
    extensionGateway: dev.sonata.android.data.SonataEngineGateway? = null,
    onExtensionVerificationRequested: (String, String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val strings = LocalSonataStrings.current
    val srcStrings = remember(settings.appLanguage) { sourcesStrings(settings.appLanguage) }
    val ecoStrings = remember(settings.appLanguage) { ecosystemStrings(settings.appLanguage) }
    val wearStrings = remember(settings.appLanguage) { resolveWearStrings(settings.appLanguage) }
    val tokens = LocalLunariaColors.current
    val statusTop = rememberSafeTopInset()
    val coroutineScope = rememberCoroutineScope()
    var route by remember { mutableStateOf<SettingsRoute>(SettingsRoute.Root) }
    var isDraggingReorder by remember { mutableStateOf(false) }
    LaunchedEffect(route) { isDraggingReorder = false }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var confirmClearDownloads by remember { mutableStateOf(false) }
    var showDiscordConsentDialog by remember { mutableStateOf(false) }
    var showDiscordLoginSheet by remember { mutableStateOf(false) }
    val rootScrollState = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }
    val categoryScrollStates = SettingsCategory.entries.associateWith { category ->
        rememberSaveable("settings_scroll_${category.name}", saver = ScrollState.Saver) { ScrollState(0) }
    }
    val platformBridge = remember(context) { SonataPlatformBridgeHolder.getOrCreate(context) }
    val connectedWearNodes by platformBridge.connectedWearNodes.collectAsStateWithLifecycle()

    val navigateBack: () -> Unit = {
        when (val current = route) {
            SettingsRoute.Root -> onBack()
            is SettingsRoute.Category -> route = SettingsRoute.Root
            is SettingsRoute.Choice -> route = current.parent
        }
    }

    BackHandler(enabled = route != SettingsRoute.Root) {
        navigateBack()
    }

    // Active theme tokens across Basic, Crimson Reliquary, and Material 3
    val pageBg = tokens.eclipseBase
    val cardBg = tokens.eclipseCard
    val dividerColor = tokens.cardStroke
    val primaryText = tokens.onSurfacePrimary
    val secondaryText = tokens.onSurfaceSecondary
    val accentTint = tokens.petalLavender

    if (confirmClearDownloads) {
        AlertDialog(
            onDismissRequest = { confirmClearDownloads = false },
            containerColor = cardBg,
            titleContentColor = primaryText,
            textContentColor = secondaryText,
            title = { Text(strings.removeAllDownloadsConfirmTitle) },
            text = {
                Text(
                    strings.removeAllDownloadsConfirmBody(
                        downloadStorageStats.trackCount,
                        formatStorageBytes(downloadStorageStats.downloadedBytes),
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearDownloads = false
                        onClearAllDownloads()
                    },
                ) {
                    Text(strings.remove, color = tokens.destructive, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearDownloads = false }) {
                    Text(strings.cancel, color = primaryText)
                }
            },
        )
    }

    if (showDiscordConsentDialog) {
        DiscordConsentWarningDialog(
            onConfirm = {
                showDiscordConsentDialog = false
                showDiscordLoginSheet = true
            },
            onDismiss = { showDiscordConsentDialog = false },
            containerColor = cardBg,
            titleColor = primaryText,
            bodyColor = secondaryText,
        )
    }

    if (showDiscordLoginSheet) {
        Dialog(
            onDismissRequest = { showDiscordLoginSheet = false },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            DiscordLoginScreen(
                onTokenCaptured = { token ->
                    showDiscordLoginSheet = false
                    onSaveDiscordToken(token)
                },
                onDismiss = { showDiscordLoginSheet = false },
                requireConsent = false,
            )
        }
    }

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
            // Compact top navigation bar with neutral back pill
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
                        .border(0.5.dp, dividerColor.copy(alpha = 0.65f), CircleShape)
                        .clickable(onClick = navigateBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.ChevronLeft,
                        contentDescription = strings.back,
                        tint = primaryText,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                val topCaption = when (val current = route) {
                    SettingsRoute.Root -> ""
                    is SettingsRoute.Category -> strings.settingsTitle
                    is SettingsRoute.Choice -> when (val p = current.parent) {
                        SettingsRoute.Root -> strings.settingsTitle
                        is SettingsRoute.Category -> p.category.localizedTitle(strings, srcStrings, ecoStrings)
                        is SettingsRoute.Choice -> p.kind.localizedTitle(strings)
                    }
                }
                if (topCaption.isNotEmpty()) {
                    Text(
                        text = topCaption,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                        color = secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable(onClick = navigateBack),
                    )
                }
                Spacer(Modifier.weight(1f))
                if (statusMessage.isNotBlank() && route == SettingsRoute.Root) {
                    Text(
                        text = "v$installedVersionName",
                        style = MaterialTheme.typography.labelMedium,
                        color = secondaryText,
                    )
                }
            }

            AnimatedContent(
                targetState = route,
                transitionSpec = {
                    val forward = targetState != SettingsRoute.Root &&
                        (initialState == SettingsRoute.Root || targetState is SettingsRoute.Choice)
                    if (forward) {
                        (slideInHorizontally(tween(240)) { it / 5 } + fadeIn(tween(200))) togetherWith
                            (slideOutHorizontally(tween(200)) { -it / 8 } + fadeOut(tween(140)))
                    } else {
                        (slideInHorizontally(tween(240)) { -it / 5 } + fadeIn(tween(200))) togetherWith
                            (slideOutHorizontally(tween(200)) { it / 8 } + fadeOut(tween(140)))
                    }
                },
                label = "sonataSettingsRoute",
                modifier = Modifier.weight(1f),
            ) { activeRoute ->
                val activeScrollState = when (activeRoute) {
                    SettingsRoute.Root -> rootScrollState
                    is SettingsRoute.Category -> categoryScrollStates[activeRoute.category] ?: rootScrollState
                    is SettingsRoute.Choice -> remember(activeRoute) { ScrollState(0) }
                }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(activeScrollState, enabled = !isDraggingReorder)
                        .padding(bottom = 36.dp),
                ) {
                    when (activeRoute) {
                        is SettingsRoute.Choice -> {
                            SettingsChoicePage(
                                kind = activeRoute.kind,
                                settings = settings,
                                cardBg = cardBg,
                                dividerColor = dividerColor,
                                primaryText = primaryText,
                                secondaryText = secondaryText,
                                accentTint = accentTint,
                                onUpdateSettings = onUpdateSettings,
                                onSelectDone = navigateBack,
                            )
                        }

                        SettingsRoute.Root, is SettingsRoute.Category -> {
                            val strings = LocalSonataStrings.current
                            val activeCategory = (activeRoute as? SettingsRoute.Category)?.category
                            val search = remember(searchQuery, activeCategory) {
                                SettingsSearchMatcher(if (activeCategory == null) searchQuery else "")
                            }

                            val pageTitle = activeCategory?.localizedTitle(strings, srcStrings, ecoStrings) ?: strings.settingsTitle
                            SettingsPageTitle(title = pageTitle, color = primaryText)

                            if (activeCategory == null) {
                                SettingsSearchField(
                                    query = searchQuery,
                                    onQueryChange = { searchQuery = it },
                                    cardBg = cardBg,
                                    primaryText = primaryText,
                                    secondaryText = secondaryText,
                                )

                                // Streaming Platforms Switcher pinned at the very top of Settings,
                                // followed by core categories and dedicated Wear OS section
                                if (!search.active) {
                                    StreamingPlatformsSwitcherSection(
                                        signedIn = signedIn,
                                        accountProfile = accountProfile,
                                        activeProvider = activeProvider,
                                        providerAccounts = providerAccounts,
                                        cardBg = cardBg,
                                        dividerColor = dividerColor,
                                        primaryText = primaryText,
                                        secondaryText = secondaryText,
                                        accentTint = accentTint,
                                        onSelectProvider = onSelectProvider,
                                        onSignInProvider = onSignInProvider,
                                        onSignOutProvider = onSignOutProvider,
                                    )

                                    Spacer(Modifier.height(14.dp))

                                    val sourcesValue = when {
                                        settings.personalOnlyMode -> srcStrings.personalOnlyModeBadge
                                        servers.isNotEmpty() -> strings.servers.enabledCountSummary(enabledServerCount, servers.size)
                                        else -> srcStrings.localTracksCount(localTrackCount)
                                    }
                                    val integrationsValue = when {
                                        connectState.activePeer != null -> connectState.activePeer.deviceName
                                        discordConnected -> strings.connectedStatus
                                        scrobbleConfig.lastfm.enabled || scrobbleConfig.listenbrainz.enabled -> strings.connectedStatus
                                        else -> null
                                    }
                                    val wearStatusValue = when {
                                        connectedWearNodes.isNotEmpty() -> connectedWearNodes.first().displayName
                                        connectState.pairedDeviceIds.isNotEmpty() ->
                                            strings.settingsV2.wearPairedCount(connectState.pairedDeviceIds.size)
                                        else -> null
                                    }
                                    val coreCategories = listOf(
                                        SettingsCategory.APPEARANCE,
                                        SettingsCategory.PLAYBACK,
                                        SettingsCategory.SOURCES,
                                        SettingsCategory.EXTENSIONS,
                                        SettingsCategory.DOWNLOADS,
                                        SettingsCategory.INTEGRATIONS,
                                        SettingsCategory.DATA_UPDATES,
                                    )
                                    SettingsGroup(
                                        cardBg = cardBg,
                                        dividerColor = dividerColor,
                                        secondaryText = secondaryText,
                                    ) {
                                        coreCategories.forEach { cat ->
                                            val rowValue = when (cat) {
                                                SettingsCategory.APPEARANCE -> appLanguageLabel(settings.appLanguage, strings)
                                                SettingsCategory.PLAYBACK -> audioQualityShortLabel(settings.audioQuality, strings)
                                                SettingsCategory.SOURCES -> sourcesValue
                                                SettingsCategory.EXTENSIONS -> null
                                                SettingsCategory.DOWNLOADS -> formatStorageBytes(downloadStorageStats.downloadedBytes)
                                                SettingsCategory.INTEGRATIONS -> integrationsValue
                                                SettingsCategory.DATA_UPDATES ->
                                                    if (updateInfo?.updateAvailable == true) {
                                                        strings.updateAvailable
                                                    } else {
                                                        "v$installedVersionName"
                                                    }
                                                SettingsCategory.WEAR_OS -> null
                                            }
                                            SettingsRow(
                                                icon = cat.icon,
                                                title = cat.localizedTitle(strings, srcStrings, ecoStrings),
                                                value = rowValue,
                                                primaryText = primaryText,
                                                secondaryText = secondaryText,
                                                onClick = { route = SettingsRoute.Category(cat) },
                                            )
                                        }
                                    }

                                    Spacer(Modifier.height(12.dp))
                                    SonataSectionDivider(alpha = 0.7f)
                                    Spacer(Modifier.height(12.dp))

                                    SettingsGroup(
                                        cardBg = cardBg,
                                        dividerColor = dividerColor,
                                        secondaryText = secondaryText,
                                    ) {
                                        SettingsRow(
                                            icon = SettingsCategory.WEAR_OS.icon,
                                            title = SettingsCategory.WEAR_OS.localizedTitle(strings, srcStrings, ecoStrings),
                                            value = wearStatusValue,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onClick = { route = SettingsRoute.Category(SettingsCategory.WEAR_OS) },
                                        )
                                    }
                                } else {
                                    // Live Search Results across all consolidated categories
                                    var matchCount = 0

                                    if (search.matches(
                                            "Streaming",
                                            "Platform",
                                            "Platforms",
                                            "YouTube",
                                            "YTM",
                                            "Tidal",
                                            "Qobuz",
                                            "Deezer",
                                            "Yayın",
                                            "Platformlar",
                                            "Платформы",
                                            "Стриминг",
                                        )
                                    ) {
                                        matchCount++
                                        StreamingPlatformsSwitcherSection(
                                            signedIn = signedIn,
                                            accountProfile = accountProfile,
                                            activeProvider = activeProvider,
                                            providerAccounts = providerAccounts,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onSelectProvider = onSelectProvider,
                                            onSignInProvider = onSignInProvider,
                                            onSignOutProvider = onSignOutProvider,
                                        )
                                    }

                                    if (search.matches(
                                            "Streaming",
                                            "Yayın",
                                            "Audio Quality",
                                            "Ses Kalitesi",
                                            "Lossless",
                                            "High",
                                            "Medium",
                                            "Audio Pipeline",
                                            "Ses Hattı",
                                            "Аудиотракт",
                                            "Codec",
                                            "Bitrate",
                                        )
                                    ) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        SettingsGroup(
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            header = strings.sectionAudioQuality,
                                            secondaryText = secondaryText,
                                        ) {
                                            SettingsRow(
                                                icon = SonataIcons.GraphicEq,
                                                title = strings.streamingQuality,
                                                value = audioQualityShortLabel(settings.audioQuality, strings),
                                                primaryText = primaryText,
                                                secondaryText = secondaryText,
                                                onClick = {
                                                    route = SettingsRoute.Choice(
                                                        SettingsChoiceKind.STREAMING_QUALITY,
                                                        SettingsRoute.Root,
                                                    )
                                                },
                                            )
                                            SettingsRow(
                                                icon = SonataIcons.GraphicEq,
                                                title = strings.audioPipeline,
                                                subtitle = strings.audioPipelineSubtitle,
                                                primaryText = primaryText,
                                                secondaryText = secondaryText,
                                                onClick = onOpenAudioPipeline,
                                            )
                                        }
                                    }

                                    if (search.matches(
                                            "Sources",
                                            "Kaynaklar",
                                            "Источники",
                                            "Personal",
                                            "Kişisel",
                                            "Личное",
                                            "Modules",
                                            "Modüller",
                                            "JioSaavn",
                                            "Local",
                                            "Yerel",
                                            "Server",
                                            "Sunucu",
                                            "Сервер",
                                            "Jellyfin",
                                            "Subsonic",
                                            "SMB",
                                            "WebDAV",
                                            "Speed Test",
                                            "Hız Testi",
                                            "Report",
                                            "History",
                                        )
                                    ) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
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
                                            onTogglePersonalOnlyMode = { enabled ->
                                                onUpdateSettings { it.copy(personalOnlyMode = enabled) }
                                            },
                                            onToggleJioSaavn = { enabled ->
                                                onUpdateSettings { it.copy(jioSaavnEnabled = enabled) }
                                            },
                                            onToggleAttributePersonalToYtm = { enabled ->
                                                onUpdateSettings { it.copy(attributePersonalToYtm = enabled) }
                                            },
                                            onToggleLocalMusic = { enabled ->
                                                onUpdateSettings { it.copy(localMusicEnabled = enabled) }
                                            },
                                            onRequestLocalPermission = onRequestLocalPermission,
                                            onRescanLocalMusic = onRescanLocalMusic,
                                            onProbeServerHealth = onProbeServerHealth,
                                            onRunServerSpeedTest = onRunServerSpeedTest,
                                            onRescanServer = onRescanServer,
                                            onOpenServers = onOpenServer,
                                            searchQuery = searchQuery,
                                            localTracks = localTracks,
                                            onPlayLocalTrack = onPlayLocalTrack,
                                            localAvailableFolders = localAvailableFolders,
                                            onToggleExcludeNonMusic = onToggleExcludeNonMusic,
                                            onToggleLocalMusicFolder = onToggleLocalMusicFolder,
                                            onAddLocalMusicFolder = onAddLocalMusicFolder,
                                            onClearLocalMusicFolders = onClearLocalMusicFolders,
                                        )
                                    }

                                    if (search.matches(
                                            "Downloads",
                                            "Download Quality",
                                            "Video",
                                            "Video Download",
                                            "1080p",
                                            "720p",
                                            "480p",
                                            "360p",
                                            "Video İndirme",
                                            "Видео",
                                            "JioSaavn",
                                            "Wi-Fi",
                                            "Storage",
                                            "Internal",
                                            "External",
                                            "Auto-download",
                                            "Liked",
                                            "MB",
                                            "Smart",
                                            "Sync",
                                            "Akıllı",
                                            "Senkronizasyon",
                                            "Синхронизация",
                                            "Pinned",
                                            "Limit",
                                            "Update",
                                            "Güncelle",
                                            "FLAC",
                                            "Opus",
                                        )
                                    ) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        DownloadsCategoryContent(
                                            settings = settings,
                                            downloadStorageStats = downloadStorageStats,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenChoice = { kind -> route = SettingsRoute.Choice(kind, SettingsRoute.Root) },
                                            onRequestClearAllDownloads = { confirmClearDownloads = true },
                                            smartSyncStatus = smartSyncStatus,
                                            onTriggerSmartSync = onTriggerSmartSync,
                                            onCancelSmartSync = onCancelSmartSync,
                                            losslessUpgradeStatus = losslessUpgradeStatus,
                                            onUpdateDownloadsToFlac = onUpdateDownloadsToFlac,
                                            activeProvider = activeProvider,
                                        )
                                    }

                                    if (search.matches(
                                            "Playback",
                                            "Gapless",
                                            "Aralıksız",
                                            "Непрерывное",
                                            "Autoplay",
                                            "Loudness",
                                            "Normalization",
                                            "ReplayGain",
                                            "Dynamic",
                                            "LUFS",
                                            "Eşitleme",
                                            "Нормализация",
                                            "Crossfade",
                                            "Geçiş",
                                            "Кроссфейд",
                                            "Automix",
                                            "ONNX",
                                            "Автомикс",
                                            "Skip Silence",
                                            "Sleep Timer",
                                            "Fade Out",
                                            "Speed",
                                            "Equalizer",
                                            "EQ",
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
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        PlaybackCategoryContent(
                                            settings = settings,
                                            eco = ecoStrings,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onUpdateSettings = onUpdateSettings,
                                            activeOutputDevice = activeOutputDevice,
                                            automixModelsStatus = automixModelsStatus,
                                            onDownloadAutomixModels = onDownloadAutomixModels,
                                            onDeleteAutomixModels = onDeleteAutomixModels,
                                            onOpenEqualizerStudio = onOpenEqualizerStudio,
                                        )
                                    }

                                    if (search.matches(
                                            "Connect",
                                            "Sonata Connect",
                                            "LAN",
                                            "PIN",
                                            "Transfer",
                                            "Aktar",
                                            "Передать",
                                            "Pair",
                                            "Eşleştir",
                                        )
                                    ) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        ConnectCategoryContent(
                                            settings = settings,
                                            eco = ecoStrings,
                                            connectState = connectState,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenConnect = onOpenConnect,
                                        )
                                    }

                                    if (search.matches(
                                            "Scrobble",
                                            "Scrobbling",
                                            "Skroplama",
                                            "Скробблинг",
                                            "Last.fm",
                                            "ListenBrainz",
                                        )
                                    ) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        ScrobblingCategoryContent(
                                            eco = ecoStrings,
                                            scrobbleConfig = scrobbleConfig,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onSaveScrobbleConfig = onSaveScrobbleConfig,
                                        )
                                    }

                                    if (search.matches(
                                            "Content",
                                            "Recents",
                                            "Top Picks",
                                            "Mood",
                                            "Videos",
                                            "Square",
                                            "Thumbnails",
                                            "Hide",
                                            "Home",
                                        )
                                    ) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        ContentPreferencesCategoryContent(
                                            settings = settings,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                        )
                                    }

                                    if (search.matches(
                                            "Appearance",
                                            "Görünüm",
                                            "Language",
                                            "Dil",
                                            "Язык",
                                            "Turkish",
                                            "Türkçe",
                                            "Russian",
                                            "Русский",
                                            "English",
                                            "Theme",
                                            "Tema",
                                            "Basic",
                                            "Crimson",
                                            "Material",
                                            "Dark",
                                            "Light",
                                            "Liquid Glass",
                                            "Dynamic Blur",
                                            "Blur",
                                            "Animation",
                                            "Full-Screen",
                                            "Cover Art",
                                            "Detail Cover",
                                            "Total Duration",
                                            "Backdrop",
                                            "Animated",
                                            "Cellular",
                                            "Lyrics",
                                            "Preview",
                                            "Word-by-Word",
                                            "Translate",
                                            "Romanize",
                                            "Offset",
                                            "Display Name",
                                            "Welcome",
                                            "Onboarding",
                                            "Görünen Ad",
                                            "Karşılama",
                                        )
                                    ) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        AppearanceCategoryContent(
                                            settings = settings,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenChoice = { kind -> route = SettingsRoute.Choice(kind, SettingsRoute.Root) },
                                            onShowWelcomeScreen = {
                                                onUpdateSettings { it.copy(onboardingCompleted = false) }
                                                onBack()
                                            },
                                        )
                                    }

                                    if (search.matches("Performance", "Refresh Rate", "120 Hz", "60 Hz", "FPS", "Glass")) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        PerformanceCategoryContent(
                                            settings = settings,
                                            supports120Hz = supports120Hz,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                        )
                                    }

                                    if (search.matches("Storage", "Cache", "Audio Cache", "Image Cache", "Clear")) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        StorageCategoryContent(
                                            downloadStorageStats = downloadStorageStats,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onOpenDownloads = { route = SettingsRoute.Category(SettingsCategory.DOWNLOADS) },
                                            onClearMediaCache = onClearMediaCache,
                                            onClearImageCache = onClearImageCache,
                                        )
                                    }

                                    if (search.matches("Data", "Stats", "Listening", "İstatistik", "Статистика", "Anonymous", "Anonim", "Counter", "Sayaç")) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        YourDataCategoryContent(
                                            settings = settings,
                                            eco = ecoStrings,
                                            statsSummary = statsSummary,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenStats = onOpenStats,
                                        )
                                    }

                                    if (search.matches(
                                            "Miscellaneous",
                                            "Status Bar",
                                            "Quality Badge",
                                            "Stop Music",
                                            "Close",
                                            "Nerd Stats",
                                            "Telemetry",
                                        )
                                    ) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        MiscellaneousCategoryContent(
                                            settings = settings,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                        )
                                    }

                                    if (search.matches(
                                            "Discord",
                                            "Rich Presence",
                                            "RPC",
                                            "Presence",
                                            "Application ID",
                                            "Timestamps",
                                            "Activity",
                                            "Status",
                                        )
                                    ) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        DiscordCategoryContent(
                                            settings = settings,
                                            discordConnected = discordConnected,
                                            discordStatus = discordStatus,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenChoice = { kind -> route = SettingsRoute.Choice(kind, SettingsRoute.Root) },
                                            onRequestSignIn = { showDiscordConsentDialog = true },
                                            onSignOut = onClearDiscordToken,
                                            onReconnect = onReconnectDiscord,
                                        )
                                    }

                                    if (search.matches("Account", "Update", "Version", "Sign in", "Sign out", "GitHub", "YouTube")) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        AccountCategoryContent(
                                            signedIn = signedIn,
                                            accountProfile = accountProfile,
                                            installedVersionName = installedVersionName,
                                            updateInfo = updateInfo,
                                            checkingUpdates = checkingUpdates,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onSignIn = onSignIn,
                                            onSignOut = onSignOut,
                                            onCheckForUpdates = onCheckForUpdates,
                                            onDownloadUpdate = onDownloadUpdate,
                                            activeProvider = activeProvider,
                                            providerAccounts = providerAccounts,
                                            onSelectProvider = onSelectProvider,
                                            onSignInProvider = onSignInProvider,
                                            onSignOutProvider = onSignOutProvider,
                                        )
                                    }

                                    if (search.matches("Wear", "Wear OS", "Watch", "Saat", "Saati Bağla", "Часы", "Pair", "Sync")) {
                                        if (matchCount > 0) SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 8.dp))
                                        matchCount++
                                        WearOsCategoryContent(
                                            strings = strings,
                                            wearStrings = wearStrings,
                                            connectedWearNodeNames = connectedWearNodes.map { it.displayName },
                                            pairedDevicesCount = connectState.pairedDeviceIds.size,
                                            activePeerName = connectState.activePeer?.deviceName,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onOpenWatchSync = onOpenWatchSync,
                                        )
                                    }

                                    if (matchCount == 0) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 48.dp, horizontal = 24.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = strings.searchNoMatch(searchQuery),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = secondaryText,
                                            )
                                        }
                                    }
                                }
                            } else {
                                when (activeCategory) {
                                    SettingsCategory.APPEARANCE -> {
                                        AppearanceCategoryContent(
                                            settings = settings,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenChoice = { kind ->
                                                route = SettingsRoute.Choice(kind, SettingsRoute.Category(activeCategory))
                                            },
                                            onShowWelcomeScreen = {
                                                onUpdateSettings { it.copy(onboardingCompleted = false) }
                                                onBack()
                                            },
                                        )
                                        SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 10.dp))
                                        PerformanceCategoryContent(
                                            settings = settings,
                                            supports120Hz = supports120Hz,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                        )
                                    }

                                    SettingsCategory.PLAYBACK -> {
                                        SettingsGroup(
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            header = strings.sectionAudioQuality,
                                            secondaryText = secondaryText,
                                        ) {
                                            SettingsRow(
                                                icon = SonataIcons.GraphicEq,
                                                title = strings.streamingQuality,
                                                value = audioQualityShortLabel(settings.audioQuality, strings),
                                                primaryText = primaryText,
                                                secondaryText = secondaryText,
                                                onClick = {
                                                    route = SettingsRoute.Choice(
                                                        SettingsChoiceKind.STREAMING_QUALITY,
                                                        SettingsRoute.Category(activeCategory),
                                                    )
                                                },
                                            )
                                            SettingsRow(
                                                icon = SonataIcons.GraphicEq,
                                                title = strings.audioPipeline,
                                                subtitle = strings.audioPipelineSubtitle,
                                                primaryText = primaryText,
                                                secondaryText = secondaryText,
                                                onClick = onOpenAudioPipeline,
                                            )
                                        }
                                        SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 10.dp))
                                        PlaybackCategoryContent(
                                            settings = settings,
                                            eco = ecoStrings,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onUpdateSettings = onUpdateSettings,
                                            activeOutputDevice = activeOutputDevice,
                                            automixModelsStatus = automixModelsStatus,
                                            onDownloadAutomixModels = onDownloadAutomixModels,
                                            onDeleteAutomixModels = onDeleteAutomixModels,
                                            onOpenEqualizerStudio = onOpenEqualizerStudio,
                                        )
                                        SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 10.dp))
                                        ContentPreferencesCategoryContent(
                                            settings = settings,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                        )
                                    }

                                    SettingsCategory.SOURCES -> {
                                        if (activeProvider == uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC) {
                                            SettingsGroup(
                                                cardBg = cardBg,
                                                dividerColor = dividerColor,
                                                header = strings.hdrYtmAccount,
                                                secondaryText = secondaryText,
                                            ) {
                                                SettingsRow(
                                                    icon = SonataIcons.Person,
                                                    title = if (signedIn) {
                                                        accountProfile?.name?.takeIf { it.isNotBlank() } ?: strings.connectedStatus
                                                    } else {
                                                        strings.notSignedInStatus
                                                    },
                                                    subtitle = if (signedIn) {
                                                        accountProfile?.handle?.takeIf { it.isNotBlank() } ?: strings.ytmSessionActive
                                                    } else {
                                                        strings.signInYtmSettingsSubtitle
                                                    },
                                                    avatarUrl = if (signedIn) accountProfile?.avatarUrl else null,
                                                    primaryText = primaryText,
                                                    secondaryText = secondaryText,
                                                    showChevron = false,
                                                    onClick = if (signedIn) null else onSignIn,
                                                )
                                                if (signedIn) {
                                                    SettingsActionRow(
                                                        title = strings.signOut,
                                                        subtitle = strings.signOutDesc,
                                                        titleColor = tokens.destructive,
                                                        secondaryText = secondaryText,
                                                        onClick = onSignOut,
                                                    )
                                                } else {
                                                    SettingsActionRow(
                                                        title = strings.signInYtmTitle,
                                                        subtitle = strings.signInYtmDesc,
                                                        titleColor = primaryText,
                                                        secondaryText = secondaryText,
                                                        onClick = onSignIn,
                                                    )
                                                }
                                            }
                                            SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 10.dp))
                                        }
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
                                            onTogglePersonalOnlyMode = { enabled ->
                                                onUpdateSettings { it.copy(personalOnlyMode = enabled) }
                                            },
                                            onToggleJioSaavn = { enabled ->
                                                onUpdateSettings { it.copy(jioSaavnEnabled = enabled) }
                                            },
                                            onToggleAttributePersonalToYtm = { enabled ->
                                                onUpdateSettings { it.copy(attributePersonalToYtm = enabled) }
                                            },
                                            onToggleLocalMusic = { enabled ->
                                                onUpdateSettings { it.copy(localMusicEnabled = enabled) }
                                            },
                                            onRequestLocalPermission = onRequestLocalPermission,
                                            onRescanLocalMusic = onRescanLocalMusic,
                                            onProbeServerHealth = onProbeServerHealth,
                                            onRunServerSpeedTest = onRunServerSpeedTest,
                                            onRescanServer = onRescanServer,
                                            onOpenServers = onOpenServer,
                                            localTracks = localTracks,
                                            onPlayLocalTrack = onPlayLocalTrack,
                                            localAvailableFolders = localAvailableFolders,
                                            onToggleExcludeNonMusic = onToggleExcludeNonMusic,
                                            onToggleLocalMusicFolder = onToggleLocalMusicFolder,
                                            onAddLocalMusicFolder = onAddLocalMusicFolder,
                                            onClearLocalMusicFolders = onClearLocalMusicFolders,
                                        )
                                    }

                                    SettingsCategory.EXTENSIONS -> {
                                        ExtensionsCategoryContent(
                                            gateway = extensionGateway,
                                            onVerificationRequested = onExtensionVerificationRequested,
                                            appLanguage = settings.appLanguage,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onDraggingChanged = { isDraggingReorder = it },
                                        )
                                    }

                                    SettingsCategory.DOWNLOADS -> {
                                        DownloadsCategoryContent(
                                            settings = settings,
                                            downloadStorageStats = downloadStorageStats,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenChoice = { kind ->
                                                route = SettingsRoute.Choice(kind, SettingsRoute.Category(activeCategory))
                                            },
                                            onRequestClearAllDownloads = { confirmClearDownloads = true },
                                            smartSyncStatus = smartSyncStatus,
                                            onTriggerSmartSync = onTriggerSmartSync,
                                            onCancelSmartSync = onCancelSmartSync,
                                            losslessUpgradeStatus = losslessUpgradeStatus,
                                            onUpdateDownloadsToFlac = onUpdateDownloadsToFlac,
                                            activeProvider = activeProvider,
                                        )
                                        SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 10.dp))
                                        StorageCategoryContent(
                                            downloadStorageStats = downloadStorageStats,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onOpenDownloads = {
                                                coroutineScope.launch {
                                                    categoryScrollStates[SettingsCategory.DOWNLOADS]?.animateScrollTo(0)
                                                }
                                            },
                                            onClearMediaCache = onClearMediaCache,
                                            onClearImageCache = onClearImageCache,
                                        )
                                    }

                                    SettingsCategory.INTEGRATIONS -> {
                                        ConnectCategoryContent(
                                            settings = settings,
                                            eco = ecoStrings,
                                            connectState = connectState,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenConnect = onOpenConnect,
                                        )
                                        SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 10.dp))
                                        DiscordCategoryContent(
                                            settings = settings,
                                            discordConnected = discordConnected,
                                            discordStatus = discordStatus,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenChoice = { kind ->
                                                route = SettingsRoute.Choice(kind, SettingsRoute.Category(activeCategory))
                                            },
                                            onRequestSignIn = { showDiscordConsentDialog = true },
                                            onSignOut = onClearDiscordToken,
                                            onReconnect = onReconnectDiscord,
                                        )
                                        SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 10.dp))
                                        ScrobblingCategoryContent(
                                            eco = ecoStrings,
                                            scrobbleConfig = scrobbleConfig,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onSaveScrobbleConfig = onSaveScrobbleConfig,
                                        )
                                    }

                                    SettingsCategory.DATA_UPDATES -> {
                                        AccountCategoryContent(
                                            signedIn = signedIn,
                                            accountProfile = accountProfile,
                                            installedVersionName = installedVersionName,
                                            updateInfo = updateInfo,
                                            checkingUpdates = checkingUpdates,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onSignIn = onSignIn,
                                            onSignOut = onSignOut,
                                            onCheckForUpdates = onCheckForUpdates,
                                            onDownloadUpdate = onDownloadUpdate,
                                            activeProvider = activeProvider,
                                            providerAccounts = providerAccounts,
                                            onSelectProvider = onSelectProvider,
                                            onSignInProvider = onSignInProvider,
                                            onSignOutProvider = onSignOutProvider,
                                        )
                                        SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 10.dp))
                                        YourDataCategoryContent(
                                            settings = settings,
                                            eco = ecoStrings,
                                            statsSummary = statsSummary,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenStats = onOpenStats,
                                        )
                                        SonataSectionDivider(alpha = 0.7f, modifier = Modifier.padding(vertical = 10.dp))
                                        MiscellaneousCategoryContent(
                                            settings = settings,
                                            search = search,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            onUpdateSettings = onUpdateSettings,
                                        )
                                    }

                                    SettingsCategory.WEAR_OS -> WearOsCategoryContent(
                                        strings = strings,
                                        wearStrings = wearStrings,
                                        connectedWearNodeNames = connectedWearNodes.map { it.displayName },
                                        pairedDevicesCount = connectState.pairedDeviceIds.size,
                                        activePeerName = connectState.activePeer?.deviceName,
                                        cardBg = cardBg,
                                        dividerColor = dividerColor,
                                        primaryText = primaryText,
                                        secondaryText = secondaryText,
                                        accentTint = accentTint,
                                        onOpenWatchSync = onOpenWatchSync,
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

@Composable
private fun WearOsCategoryContent(
    strings: dev.sonata.android.ui.i18n.SonataStrings,
    wearStrings: dev.sonata.android.ui.i18n.WearStrings,
    connectedWearNodeNames: List<String>,
    pairedDevicesCount: Int,
    activePeerName: String?,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onOpenWatchSync: (() -> Unit)?,
) {
    val statusDetail = when {
        connectedWearNodeNames.isNotEmpty() ->
            strings.settingsV2.wearDataLayerActive(connectedWearNodeNames.joinToString(", "))
        !activePeerName.isNullOrBlank() ->
            strings.settingsV2.wearDataLayerActive(activePeerName)
        pairedDevicesCount > 0 ->
            strings.settingsV2.wearPairedCount(pairedDevicesCount)
        else ->
            strings.settingsV2.wearNotPaired
    }
    val statusValue = when {
        connectedWearNodeNames.isNotEmpty() -> connectedWearNodeNames.first()
        pairedDevicesCount > 0 -> pairedDevicesCount.toString()
        else -> null
    }
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.settingsV2.catWearOs,
        footer = if (onOpenWatchSync == null) strings.settingsV2.wearFossOnlyNote else null,
        secondaryText = secondaryText,
    ) {
        SettingsRow(
            icon = WatchIcon,
            title = strings.settingsV2.wearPairingStatusTitle,
            subtitle = statusDetail,
            value = statusValue,
            primaryText = primaryText,
            secondaryText = secondaryText,
            showChevron = false,
            onClick = null,
        )
        if (onOpenWatchSync != null) {
            SettingsActionRow(
                title = wearStrings.syncToWatchTitle,
                subtitle = strings.settingsV2.wearSyncActionSubtitle,
                titleColor = accentTint,
                secondaryText = secondaryText,
                onClick = onOpenWatchSync,
            )
        }
    }
}

