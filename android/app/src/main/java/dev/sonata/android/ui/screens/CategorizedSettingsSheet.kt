/*
 * Monochrome Inset-Grouped Settings Screen for Sonata Android.
 *
 * Implements a pure monochrome inset-grouped settings hierarchy
 * consistent across all design themes (pure black/white canvas, neutral surface
 * cards, hairline inset dividers, and accented switches):
 * - Root screen with large "Settings" display title, live search across all
 *   categories, pinned Account & Audio Quality groups, and drill-down categories.
 * - Single [SettingsCategoryRegistry] & [RenderSettingsSection] shared by both
 *   live search results and category detail pages.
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sonata.android.AudioOutputDeviceInfo
import dev.sonata.android.data.CarLyricsStyle
import dev.sonata.android.data.LocalAudioTrack
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.viewmodel.ExtensionSessionCoordinator
import dev.sonata.android.viewmodel.ScrobbleConnectionStatus
import dev.sonata.android.data.LosslessUpgradeStatus
import dev.sonata.android.data.SmartSyncStatus
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataPlatformBridgeHolder
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.discord.DiscordLoginScreen
import dev.sonata.android.discord.DiscordRpcStatus
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataSectionDivider
import dev.sonata.android.ui.i18n.EcosystemStrings
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.WearStrings
import dev.sonata.android.ui.i18n.ecosystemStrings
import dev.sonata.android.ui.i18n.resolveWearStrings
import dev.sonata.android.ui.i18n.sourcesStrings
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.screens.settings.AccountCategoryContent
import dev.sonata.android.ui.screens.settings.AndroidAutoCategoryContent
import dev.sonata.android.ui.screens.settings.AppearanceCategoryContent
import dev.sonata.android.ui.screens.settings.ContentPreferencesCategoryContent
import dev.sonata.android.ui.screens.settings.DiscordCategoryContent
import dev.sonata.android.ui.screens.settings.DownloadsCategoryContent
import dev.sonata.android.ui.screens.settings.ExtensionsCategoryContent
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
import dev.sonata.android.ui.screens.settings.SettingsAiModelsSection
import dev.sonata.android.ui.screens.settings.SettingsSearchMatcher
import dev.sonata.android.ui.screens.settings.StorageCategoryContent
import dev.sonata.android.ui.screens.settings.StreamingPlatformsSwitcherSection
import dev.sonata.android.ui.screens.settings.YourDataCategoryContent
import dev.sonata.android.ui.screens.settings.appLanguageLabel
import dev.sonata.android.ui.screens.settings.audioQualityShortLabel
import dev.sonata.android.ui.screens.settings.formatStorageBytes
import dev.sonata.android.ui.screens.settings.localizedTitle
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.SonataMotion
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidCatalogProvider
import uniffi.sonata_android.AndroidLastFmConfig
import uniffi.sonata_android.AndroidListenBrainzConfig
import uniffi.sonata_android.AndroidModelAnalysisCounts
import uniffi.sonata_android.AndroidProviderAccountStatus
import uniffi.sonata_android.AndroidScrobbleConfig
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidHfModelStatus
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

private val CarIcon: ImageVector = ImageVector.Builder(
    name = "Car",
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
        // Roof and windshield
        moveTo(5f, 11f)
        lineTo(6.9f, 6.2f)
        quadTo(7.4f, 5f, 8.7f, 5f)
        lineTo(15.3f, 5f)
        quadTo(16.6f, 5f, 17.1f, 6.2f)
        lineTo(19f, 11f)
        // Body
        moveTo(3f, 13f)
        quadTo(3f, 11f, 5f, 11f)
        lineTo(19f, 11f)
        quadTo(21f, 11f, 21f, 13f)
        lineTo(21f, 17f)
        lineTo(3f, 17f)
        close()
        // Wheels
        moveTo(5f, 17f); lineTo(5f, 19.2f); lineTo(8f, 19.2f); lineTo(8f, 17f)
        moveTo(16f, 17f); lineTo(16f, 19.2f); lineTo(19f, 19.2f); lineTo(19f, 17f)
        // Headlights
        moveTo(6.5f, 14f); lineTo(8f, 14f)
        moveTo(16f, 14f); lineTo(17.5f, 14f)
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
    ANDROID_AUTO(CarIcon),
    WEAR_OS(WatchIcon),
}

@Immutable
data class SettingsAppearanceBundle(
    val supports120Hz: Boolean = false,
)

@Immutable
data class SettingsPlaybackBundle(
    val activeOutputDevice: AudioOutputDeviceInfo = AudioPipelineCoordinator.shared.activeOutputDevice.value,
    val onOpenEqualizerStudio: () -> Unit = {},
    val onOpenAudioPipeline: () -> Unit = {},
    val hfModelsStatus: List<AndroidHfModelStatus> = emptyList(),
    val modelAnalysisCounts: AndroidModelAnalysisCounts? = null,
    val hfModelsSyncing: Boolean = false,
    val hfModelsMessage: String? = null,
    val onSyncHfModels: (Boolean) -> Unit = {},
    val onDownloadHfModel: (String) -> Unit = {},
)

@Immutable
data class SettingsSourcesBundle(
    val signedIn: Boolean = false,
    val accountProfile: AndroidAccountProfile? = null,
    val activeProvider: AndroidCatalogProvider = AndroidCatalogProvider.YOU_TUBE_MUSIC,
    val providerAccounts: List<AndroidProviderAccountStatus> = emptyList(),
    val onSignIn: () -> Unit = {},
    val onSignOut: () -> Unit = {},
    val onSelectProvider: (AndroidCatalogProvider) -> Unit = {},
    val onSignInProvider: (AndroidCatalogProvider) -> Unit = { onSignIn() },
    val onSignOutProvider: (AndroidCatalogProvider) -> Unit = { onSignOut() },
    val servers: List<AndroidServerProfile> = emptyList(),
    val serverDiagnostics: Map<String, ServerDiagnosticState> = emptyMap(),
    val serverCount: Int = servers.size,
    val enabledServerCount: Int = servers.count { it.enabled },
    val onOpenServers: () -> Unit = {},
    val onOpenServer: (String?) -> Unit = { onOpenServers() },
    val onProbeServerHealth: (String) -> Unit = {},
    val onRunServerSpeedTest: (String) -> Unit = {},
    val onRescanServer: (String) -> Unit = {},
    val localTrackCount: Int = 0,
    val localPermissionGranted: Boolean = true,
    val localTracks: List<LocalAudioTrack> = emptyList(),
    val localAvailableFolders: List<String> = emptyList(),
    val onRequestLocalPermission: () -> Unit = {},
    val onRescanLocalMusic: () -> Unit = {},
    val onPlayLocalTrack: (AndroidTrack, List<AndroidTrack>) -> Unit = { _, _ -> },
    val onToggleExcludeNonMusic: (Boolean) -> Unit = {},
    val onToggleLocalMusicFolder: (String) -> Unit = {},
    val onAddLocalMusicFolder: () -> Unit = {},
    val onClearLocalMusicFolders: () -> Unit = {},
    val extensionSessionCoordinator: ExtensionSessionCoordinator? = null,
    val onExtensionVerificationRequested: (String, String) -> Unit = { _, _ -> },
)

@Immutable
data class SettingsDownloadsBundle(
    val downloadStorageStats: SonataDownloadManager.DownloadStorageStats = SonataDownloadManager.DownloadStorageStats(
        trackCount = 0,
        downloadedBytes = 0L,
        availableBytes = 0L,
        totalBytes = 0L,
        locationLabel = "",
    ),
    val smartSyncStatus: SmartSyncStatus = SmartSyncStatus(),
    val losslessUpgradeStatus: LosslessUpgradeStatus = LosslessUpgradeStatus(),
    val onTriggerSmartSync: () -> Unit = {},
    val onCancelSmartSync: () -> Unit = {},
    val onUpdateDownloadsToFlac: () -> Unit = {},
    val onClearMediaCache: () -> Unit = {},
    val onClearImageCache: () -> Unit = {},
    val onClearAllDownloads: () -> Unit = {},
    val onPickDownloadFolder: () -> Unit = {},
    val onSelectDownloadStorage: (dev.sonata.android.data.DownloadStorageLocation) -> Unit = {},
)

@Immutable
data class SettingsEcosystemBundle(
    val statusMessage: String = "",
    val installedVersionName: String = "",
    val updateInfo: AndroidUpdateInfo? = null,
    val checkingUpdates: Boolean = false,
    val onCheckForUpdates: () -> Unit = {},
    val onDownloadUpdate: () -> Unit = {},
    val discordConnected: Boolean = false,
    val discordStatus: DiscordRpcStatus = DiscordRpcStatus.Disconnected,
    val onSaveDiscordToken: (String) -> Unit = {},
    val onClearDiscordToken: () -> Unit = {},
    val onReconnectDiscord: () -> Unit = {},
    val scrobbleConfig: AndroidScrobbleConfig = AndroidScrobbleConfig(
        lastfm = AndroidLastFmConfig(false, "", "", "", ""),
        listenbrainz = AndroidListenBrainzConfig(false, "", ""),
    ),
    val lastFmStatus: ScrobbleConnectionStatus = ScrobbleConnectionStatus.Idle,
    val listenBrainzStatus: ScrobbleConnectionStatus = ScrobbleConnectionStatus.Idle,
    val onSaveScrobbleConfig: (AndroidScrobbleConfig) -> Unit = {},
    val onTestLastFm: (apiKey: String, apiSecret: String, sessionKey: String, username: String) -> Unit = { _, _, _, _ -> },
    val onTestListenBrainz: (token: String, username: String) -> Unit = { _, _ -> },
    val statsSummary: AndroidStatsSummary? = null,
    val onOpenStats: () -> Unit = {},
    val onOpenWatchSync: (() -> Unit)? = null,
    val previewTrack: AndroidTrack? = null,
    val previewLyrics: List<uniffi.sonata_android.AndroidLyricLine> = emptyList(),
    val previewIsPlaying: Boolean = false,
    val previewPositionMsProvider: () -> Long = { 0L },
)

internal enum class SettingsSectionId {
    STREAMING_PLATFORMS,
    AUDIO_QUALITY,
    YTM_ACCOUNT,
    SOURCES_HUB,
    EXTENSIONS,
    DOWNLOADS,
    PLAYBACK,
    AI_MODELS,
    SCROBBLING,
    CONTENT_PREFERENCES,
    APPEARANCE,
    PERFORMANCE,
    STORAGE,
    YOUR_DATA,
    MISCELLANEOUS,
    DISCORD,
    ANDROID_AUTO,
    ACCOUNT,
    WEAR_OS,
}

internal object SettingsCategoryRegistry {
    internal data class SearchEntry(
        val section: SettingsSectionId,
        val keywords: Array<String>,
    )

    private val categoryMap: Map<SettingsCategory, List<SettingsSectionId>> = mapOf(
        SettingsCategory.APPEARANCE to listOf(SettingsSectionId.APPEARANCE, SettingsSectionId.PERFORMANCE),
        SettingsCategory.PLAYBACK to listOf(
            SettingsSectionId.AUDIO_QUALITY,
            SettingsSectionId.PLAYBACK,
            SettingsSectionId.AI_MODELS,
            SettingsSectionId.CONTENT_PREFERENCES,
        ),
        SettingsCategory.SOURCES to listOf(SettingsSectionId.YTM_ACCOUNT, SettingsSectionId.SOURCES_HUB),
        SettingsCategory.EXTENSIONS to listOf(SettingsSectionId.EXTENSIONS),
        SettingsCategory.DOWNLOADS to listOf(SettingsSectionId.DOWNLOADS, SettingsSectionId.STORAGE),
        SettingsCategory.INTEGRATIONS to listOf(
            SettingsSectionId.DISCORD,
            SettingsSectionId.SCROBBLING,
        ),
        SettingsCategory.DATA_UPDATES to listOf(
            SettingsSectionId.ACCOUNT,
            SettingsSectionId.YOUR_DATA,
            SettingsSectionId.MISCELLANEOUS,
        ),
        SettingsCategory.ANDROID_AUTO to listOf(SettingsSectionId.ANDROID_AUTO),
        SettingsCategory.WEAR_OS to listOf(SettingsSectionId.WEAR_OS),
    )

    val searchableSections: List<SearchEntry> = listOf(
        SearchEntry(
            SettingsSectionId.STREAMING_PLATFORMS,
            arrayOf(
                "Streaming", "Platform", "Platforms", "YouTube", "YTM", "Tidal",
                "Qobuz", "Deezer", "Yayın", "Platformlar", "Платформы", "Стриминг",
            ),
        ),
        SearchEntry(
            SettingsSectionId.AUDIO_QUALITY,
            arrayOf(
                "Streaming", "Yayın", "Audio Quality", "Ses Kalitesi", "Lossless",
                "High", "Medium", "Audio Pipeline", "Ses Hattı", "Аудиотракт",
                "Codec", "Bitrate",
            ),
        ),
        SearchEntry(
            SettingsSectionId.SOURCES_HUB,
            arrayOf(
                "Sources", "Kaynaklar", "Источники", "Personal", "Kişisel", "Личное",
                "Modules", "Modüller", "JioSaavn", "Local", "Yerel", "Server",
                "Sunucu", "Сервер", "Jellyfin", "Subsonic", "SMB", "WebDAV",
                "Speed Test", "Hız Testi", "Report", "History",
            ),
        ),
        SearchEntry(
            SettingsSectionId.EXTENSIONS,
            arrayOf("Extensions", "Eklentiler", "Расширения", "Plugin"),
        ),
        SearchEntry(
            SettingsSectionId.DOWNLOADS,
            arrayOf(
                "Downloads", "Download Quality", "Video", "Video Download",
                "1080p", "720p", "480p", "360p", "Video İndirme", "Видео",
                "JioSaavn", "Wi-Fi", "Storage", "Internal", "External",
                "Auto-download", "Liked", "MB", "Smart", "Sync", "Akıllı",
                "Senkronizasyon", "Синхронизация", "Pinned", "Limit",
                "Update", "Güncelle", "FLAC", "Opus",
            ),
        ),
        SearchEntry(
            SettingsSectionId.PLAYBACK,
            arrayOf(
                "Playback", "Gapless", "Aralıksız", "Непрерывное", "Autoplay",
                "Loudness", "Normalization", "ReplayGain", "Dynamic", "LUFS",
                "Eşitleme", "Нормализация", "Crossfade", "Geçiş", "Кроссфейд",
                "Automix", "ONNX", "Автомикс", "Skip Silence", "Sleep Timer",
                "Fade Out", "Speed", "Equalizer", "EQ", "Preset", "Device",
                "Auto EQ", "Bluetooth", "USB", "Cihaz", "Ön Ayar",
                "Устройство", "Пресет",
            ),
        ),
        SearchEntry(
            SettingsSectionId.AI_MODELS,
            arrayOf(
                "AI", "Models", "Model", "ONNX", "CLAP", "Beat This", "Silero", "VAD",
                "Hugging Face", "Discovery", "Automix", "Smart Mix", "Yapay Zeka",
                "Модели", "ИИ", "Автомикс", "Миксы",
            ),
        ),
        SearchEntry(
            SettingsSectionId.ANDROID_AUTO,
            arrayOf(
                "Android Auto", "Car", "Automotive", "Araç", "Araba", "Авто",
                "Lyrics", "Karaoke", "Shuffle", "DJ", "Bluetooth", "Steering", "Direksiyon",
                "DHU", "Head unit", "Screen on", "Grid", "Izgara",
            ),
        ),
        SearchEntry(
            SettingsSectionId.SCROBBLING,
            arrayOf("Scrobble", "Scrobbling", "Skroplama", "Скробблинг", "Last.fm", "ListenBrainz"),
        ),
        SearchEntry(
            SettingsSectionId.CONTENT_PREFERENCES,
            arrayOf("Content", "Recents", "Top Picks", "Mood", "Videos", "Square", "Thumbnails", "Hide", "Home"),
        ),
        SearchEntry(
            SettingsSectionId.APPEARANCE,
            arrayOf(
                "Appearance", "Görünüm", "Language", "Dil", "Язык", "Turkish", "Türkçe",
                "Russian", "Русский", "English", "Theme", "Tema", "Basic", "Crimson",
                "Material", "Dark", "Light", "Liquid Glass", "Dynamic Blur", "Blur",
                "Animation", "Full-Screen", "Cover Art", "Detail Cover", "Total Duration",
                "Backdrop", "Animated", "Cellular", "Lyrics", "Preview", "Word-by-Word",
                "Translate", "Romanize", "Offset", "Display Name", "Welcome",
                "Onboarding", "Görünen Ad", "Karşılama",
            ),
        ),
        SearchEntry(
            SettingsSectionId.PERFORMANCE,
            arrayOf("Performance", "Refresh Rate", "120 Hz", "60 Hz", "FPS", "Glass"),
        ),
        SearchEntry(
            SettingsSectionId.STORAGE,
            arrayOf("Storage", "Cache", "Audio Cache", "Image Cache", "Clear"),
        ),
        SearchEntry(
            SettingsSectionId.YOUR_DATA,
            arrayOf("Data", "Stats", "Listening", "İstatistik", "Статистика", "Anonymous", "Anonim", "Counter", "Sayaç"),
        ),
        SearchEntry(
            SettingsSectionId.MISCELLANEOUS,
            arrayOf("Miscellaneous", "Status Bar", "Quality Badge", "Stop Music", "Close", "Nerd Stats", "Telemetry"),
        ),
        SearchEntry(
            SettingsSectionId.DISCORD,
            arrayOf("Discord", "Rich Presence", "RPC", "Presence", "Application ID", "Timestamps", "Activity", "Status"),
        ),
        SearchEntry(
            SettingsSectionId.ACCOUNT,
            arrayOf("Account", "Update", "Version", "Sign in", "Sign out", "GitHub", "YouTube"),
        ),
        SearchEntry(
            SettingsSectionId.WEAR_OS,
            arrayOf("Wear", "Wear OS", "Watch", "Saat", "Saati Bağla", "Часы", "Pair", "Sync"),
        ),
    )

    fun sectionsFor(category: SettingsCategory): List<SettingsSectionId> =
        categoryMap[category].orEmpty()
}

/**
 * Full-screen monochrome grouped Settings experience for Sonata Android.
 */
@Composable
fun SonataSettingsScreen(
    settings: SonataSettingsState,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    appearance: SettingsAppearanceBundle = SettingsAppearanceBundle(),
    playback: SettingsPlaybackBundle = SettingsPlaybackBundle(),
    sources: SettingsSourcesBundle = SettingsSourcesBundle(),
    downloads: SettingsDownloadsBundle = SettingsDownloadsBundle(),
    ecosystem: SettingsEcosystemBundle = SettingsEcosystemBundle(),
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
    var showDiscordLoginSheet by remember { mutableStateOf(false) }
    val rootListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    val categoryListStates = remember { mutableMapOf<SettingsCategory, LazyListState>() }
    val getCategoryListState: (SettingsCategory) -> LazyListState = remember {
        { category -> categoryListStates.getOrPut(category) { LazyListState() } }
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
                        downloads.downloadStorageStats.trackCount,
                        formatStorageBytes(downloads.downloadStorageStats.downloadedBytes),
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearDownloads = false
                        downloads.onClearAllDownloads()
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
                    ecosystem.onSaveDiscordToken(token)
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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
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
                if (ecosystem.statusMessage.isNotBlank() && route == SettingsRoute.Root) {
                    Text(
                        text = "v${ecosystem.installedVersionName}",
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
                        (slideInHorizontally(tween(SonataMotion.StandardMs, easing = SonataMotion.SignatureEasing)) { it / 5 } +
                            fadeIn(tween(SonataMotion.StandardMs, easing = SonataMotion.SignatureEasing))) togetherWith
                            (slideOutHorizontally(tween(SonataMotion.StandardMs, easing = SonataMotion.SignatureEasing)) { -it / 8 } +
                                fadeOut(tween(SonataMotion.SnappyMs, easing = SonataMotion.SignatureEasing)))
                    } else {
                        (slideInHorizontally(tween(SonataMotion.StandardMs, easing = SonataMotion.SignatureEasing)) { -it / 5 } +
                            fadeIn(tween(SonataMotion.StandardMs, easing = SonataMotion.SignatureEasing))) togetherWith
                            (slideOutHorizontally(tween(SonataMotion.StandardMs, easing = SonataMotion.SignatureEasing)) { it / 8 } +
                                fadeOut(tween(SonataMotion.SnappyMs, easing = SonataMotion.SignatureEasing)))
                    }
                },
                label = "sonataSettingsRoute",
                modifier = Modifier.weight(1f),
            ) { activeRoute ->
                when (activeRoute) {
                    is SettingsRoute.Choice -> {
                        val choiceScroll = remember(activeRoute) { ScrollState(0) }
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(choiceScroll, enabled = !isDraggingReorder)
                                .padding(bottom = 36.dp),
                        ) {
                            SettingsChoicePage(
                                kind = activeRoute.kind,
                                settings = settings,
                                cardBg = cardBg,
                                dividerColor = dividerColor,
                                primaryText = primaryText,
                                secondaryText = secondaryText,
                                accentTint = accentTint,
                                onUpdateSettings = onUpdateSettings,
                                onSelectDownloadStorage = downloads.onSelectDownloadStorage,
                                onPickDownloadFolder = downloads.onPickDownloadFolder,
                                onSelectDone = navigateBack,
                            )
                        }
                    }

                    SettingsRoute.Root, is SettingsRoute.Category -> {
                        val activeCategory = (activeRoute as? SettingsRoute.Category)?.category
                        val activeListState = if (activeCategory == null) {
                            rootListState
                        } else {
                            getCategoryListState(activeCategory)
                        }
                        val search = remember(searchQuery, activeCategory) {
                            SettingsSearchMatcher(if (activeCategory == null) searchQuery else "")
                        }
                        val pageTitle = activeCategory?.localizedTitle(strings, srcStrings, ecoStrings)
                            ?: strings.settingsTitle
                        val matchingSections = remember(searchQuery, activeCategory) {
                            if (activeCategory == null && search.active) {
                                SettingsCategoryRegistry.searchableSections
                                    .filter { search.matches(*it.keywords) }
                                    .map { it.section }
                            } else {
                                emptyList()
                            }
                        }
                        val categorySections = remember(activeCategory, sources.activeProvider) {
                            if (activeCategory != null) {
                                SettingsCategoryRegistry.sectionsFor(activeCategory).filter { section ->
                                    section != SettingsSectionId.YTM_ACCOUNT ||
                                        sources.activeProvider == AndroidCatalogProvider.YOU_TUBE_MUSIC
                                }
                            } else {
                                emptyList()
                            }
                        }
                        val wearNodeNames = remember(connectedWearNodes) {
                            connectedWearNodes.map { it.displayName }
                        }

                        LazyColumn(
                            state = activeListState,
                            userScrollEnabled = !isDraggingReorder,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 36.dp),
                        ) {
                            item(key = "settings_title") {
                                SettingsPageTitle(title = pageTitle, color = primaryText)
                            }
                            if (activeCategory == null) {
                                item(key = "settings_search") {
                                    SettingsSearchField(
                                        query = searchQuery,
                                        onQueryChange = { searchQuery = it },
                                        cardBg = cardBg,
                                        primaryText = primaryText,
                                        secondaryText = secondaryText,
                                    )
                                }
                                if (!search.active) {
                                    item(key = "settings_root_list") {
                                        SettingsRootCategoryList(
                                            settings = settings,
                                            sources = sources,
                                            downloads = downloads,
                                            ecosystem = ecosystem,
                                            connectedWearNodeNames = wearNodeNames,
                                            strings = strings,
                                            srcStrings = srcStrings,
                                            ecoStrings = ecoStrings,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            onSelectCategory = { route = SettingsRoute.Category(it) },
                                        )
                                    }
                                } else if (matchingSections.isEmpty()) {
                                    item(key = "settings_search_empty") {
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
                                } else {
                                    itemsIndexed(
                                        items = matchingSections,
                                        key = { _, section -> "search_${section.name}" },
                                    ) { idx, section ->
                                        if (idx > 0) {
                                            SonataSectionDivider(
                                                alpha = 0.7f,
                                                modifier = Modifier.padding(vertical = 8.dp),
                                            )
                                        }
                                        RenderSettingsSection(
                                            section = section,
                                            settings = settings,
                                            appearance = appearance,
                                            playback = playback,
                                            sources = sources,
                                            downloads = downloads,
                                            ecosystem = ecosystem,
                                            connectedWearNodeNames = wearNodeNames,
                                            search = search,
                                            activeSearchQuery = searchQuery,
                                            strings = strings,
                                            ecoStrings = ecoStrings,
                                            wearStrings = wearStrings,
                                            cardBg = cardBg,
                                            dividerColor = dividerColor,
                                            primaryText = primaryText,
                                            secondaryText = secondaryText,
                                            accentTint = accentTint,
                                            destructiveColor = tokens.destructive,
                                            onUpdateSettings = onUpdateSettings,
                                            onOpenChoice = { kind ->
                                                route = SettingsRoute.Choice(kind, SettingsRoute.Root)
                                            },
                                            onOpenDownloads = {
                                                route = SettingsRoute.Category(SettingsCategory.DOWNLOADS)
                                            },
                                            onRequestClearAllDownloads = { confirmClearDownloads = true },
                                            onRequestDiscordSignIn = {
    if (!dev.sonata.android.discord.DiscordOAuth.launchAuthorization(context)) {
        showDiscordLoginSheet = true
    }
},
                                            onDraggingChanged = { isDraggingReorder = it },
                                            onBack = onBack,
                                        )
                                    }
                                }
                            } else {
                                itemsIndexed(
                                    items = categorySections,
                                    key = { _, section -> "cat_${activeCategory.name}_${section.name}" },
                                ) { idx, section ->
                                    if (idx > 0) {
                                        SonataSectionDivider(
                                            alpha = 0.7f,
                                            modifier = Modifier.padding(vertical = 10.dp),
                                        )
                                    }
                                    RenderSettingsSection(
                                        section = section,
                                        settings = settings,
                                        appearance = appearance,
                                        playback = playback,
                                        sources = sources,
                                        downloads = downloads,
                                        ecosystem = ecosystem,
                                        connectedWearNodeNames = wearNodeNames,
                                        search = search,
                                        activeSearchQuery = "",
                                        strings = strings,
                                        ecoStrings = ecoStrings,
                                        wearStrings = wearStrings,
                                        cardBg = cardBg,
                                        dividerColor = dividerColor,
                                        primaryText = primaryText,
                                        secondaryText = secondaryText,
                                        accentTint = accentTint,
                                        destructiveColor = tokens.destructive,
                                        onUpdateSettings = onUpdateSettings,
                                        onOpenChoice = { kind ->
                                            route = SettingsRoute.Choice(kind, SettingsRoute.Category(activeCategory))
                                        },
                                        onOpenDownloads = {
                                            coroutineScope.launch {
                                                getCategoryListState(SettingsCategory.DOWNLOADS).animateScrollToItem(0)
                                            }
                                        },
                                        onRequestClearAllDownloads = { confirmClearDownloads = true },
                                        onRequestDiscordSignIn = {
    if (!dev.sonata.android.discord.DiscordOAuth.launchAuthorization(context)) {
        showDiscordLoginSheet = true
    }
},
                                        onDraggingChanged = { isDraggingReorder = it },
                                        onBack = onBack,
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
private fun SettingsRootCategoryList(
    settings: SonataSettingsState,
    sources: SettingsSourcesBundle,
    downloads: SettingsDownloadsBundle,
    ecosystem: SettingsEcosystemBundle,
    connectedWearNodeNames: List<String>,
    strings: SonataStrings,
    srcStrings: dev.sonata.android.ui.i18n.SourcesStrings,
    ecoStrings: EcosystemStrings,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onSelectCategory: (SettingsCategory) -> Unit,
) {
    StreamingPlatformsSwitcherSection(
        signedIn = sources.signedIn,
        accountProfile = sources.accountProfile,
        activeProvider = sources.activeProvider,
        providerAccounts = sources.providerAccounts,
        cardBg = cardBg,
        dividerColor = dividerColor,
        primaryText = primaryText,
        secondaryText = secondaryText,
        accentTint = accentTint,
        onSelectProvider = sources.onSelectProvider,
        onSignInProvider = sources.onSignInProvider,
        onSignOutProvider = sources.onSignOutProvider,
    )

    Spacer(Modifier.height(14.dp))

    val sourcesValue = when {
        settings.personalOnlyMode -> srcStrings.personalOnlyModeBadge
        sources.servers.isNotEmpty() -> strings.servers.enabledCountSummary(
            sources.enabledServerCount,
            sources.serverCount,
        )
        else -> srcStrings.localTracksCount(sources.localTrackCount)
    }
    val integrationsValue = when {
        ecosystem.discordConnected -> strings.connectedStatus
        ecosystem.scrobbleConfig.lastfm.enabled || ecosystem.scrobbleConfig.listenbrainz.enabled ->
            strings.connectedStatus
        else -> null
    }
    val carStatusValue = when {
        settings.carLyricsEnabled -> {
            val styleLabel = when (settings.carLyricsStyle) {
                CarLyricsStyle.OFF -> ecoStrings.carLyricsStyleOff
                CarLyricsStyle.TEXT -> ecoStrings.carLyricsStyleText
                CarLyricsStyle.LINES -> ecoStrings.carLyricsStyleLines
                CarLyricsStyle.KARAOKE -> ecoStrings.carLyricsStyleKaraoke
            }
            "${ecoStrings.carLyricsTitle} · $styleLabel"
        }
        settings.carFoldersCsv.isNotBlank() -> {
            SonataAutoBrowser.rootFolderIds(settings.carFoldersCsv).joinToString(" · ") { folderId ->
                when (folderId) {
                    SonataAutoBrowser.HOME_ID -> ecoStrings.autoHome
                    SonataAutoBrowser.MADE_FOR_YOU_ID -> ecoStrings.autoMadeForYou
                    SonataAutoBrowser.RECENT_ID -> ecoStrings.autoRecents
                    SonataAutoBrowser.LIKED_ID -> ecoStrings.autoLikedMusic
                    SonataAutoBrowser.PLAYLISTS_ID -> ecoStrings.autoPlaylists
                    SonataAutoBrowser.DOWNLOADS_ID -> ecoStrings.autoDownloads
                    SonataAutoBrowser.LOCAL_ID -> ecoStrings.autoLocalMusic
                    else -> ecoStrings.autoLibrary
                }
            }
        }
        else -> "Android Auto"
    }
    val wearStatusValue = if (connectedWearNodeNames.isNotEmpty()) {
        connectedWearNodeNames.first()
    } else {
        null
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
                SettingsCategory.DOWNLOADS -> formatStorageBytes(downloads.downloadStorageStats.downloadedBytes)
                SettingsCategory.INTEGRATIONS -> integrationsValue
                SettingsCategory.DATA_UPDATES ->
                    if (ecosystem.updateInfo?.updateAvailable == true) {
                        strings.updateAvailable
                    } else {
                        "v${ecosystem.installedVersionName}"
                    }
                SettingsCategory.ANDROID_AUTO -> null
                SettingsCategory.WEAR_OS -> null
            }
            SettingsRow(
                icon = cat.icon,
                title = cat.localizedTitle(strings, srcStrings, ecoStrings),
                value = rowValue,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onClick = { onSelectCategory(cat) },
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
            icon = SettingsCategory.ANDROID_AUTO.icon,
            title = SettingsCategory.ANDROID_AUTO.localizedTitle(strings, srcStrings, ecoStrings),
            value = carStatusValue,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onClick = { onSelectCategory(SettingsCategory.ANDROID_AUTO) },
        )
        SettingsRow(
            icon = SettingsCategory.WEAR_OS.icon,
            title = SettingsCategory.WEAR_OS.localizedTitle(strings, srcStrings, ecoStrings),
            value = wearStatusValue,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onClick = { onSelectCategory(SettingsCategory.WEAR_OS) },
        )
    }
}

@Composable
private fun RenderSettingsSection(
    section: SettingsSectionId,
    settings: SonataSettingsState,
    appearance: SettingsAppearanceBundle,
    playback: SettingsPlaybackBundle,
    sources: SettingsSourcesBundle,
    downloads: SettingsDownloadsBundle,
    ecosystem: SettingsEcosystemBundle,
    connectedWearNodeNames: List<String>,
    search: SettingsSearchMatcher,
    activeSearchQuery: String,
    strings: SonataStrings,
    ecoStrings: EcosystemStrings,
    wearStrings: WearStrings,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    destructiveColor: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onOpenChoice: (SettingsChoiceKind) -> Unit,
    onOpenDownloads: () -> Unit,
    onRequestClearAllDownloads: () -> Unit,
    onRequestDiscordSignIn: () -> Unit,
    onDraggingChanged: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    when (section) {
        SettingsSectionId.STREAMING_PLATFORMS -> StreamingPlatformsSwitcherSection(
            signedIn = sources.signedIn,
            accountProfile = sources.accountProfile,
            activeProvider = sources.activeProvider,
            providerAccounts = sources.providerAccounts,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            accentTint = accentTint,
            onSelectProvider = sources.onSelectProvider,
            onSignInProvider = sources.onSignInProvider,
            onSignOutProvider = sources.onSignOutProvider,
        )

        SettingsSectionId.AUDIO_QUALITY -> SettingsGroup(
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
                onClick = { onOpenChoice(SettingsChoiceKind.STREAMING_QUALITY) },
            )
            SettingsRow(
                icon = SonataIcons.GraphicEq,
                title = strings.audioPipeline,
                subtitle = strings.audioPipelineSubtitle,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onClick = playback.onOpenAudioPipeline,
            )
        }

        SettingsSectionId.YTM_ACCOUNT -> SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.hdrYtmAccount,
            secondaryText = secondaryText,
        ) {
            SettingsRow(
                icon = SonataIcons.Person,
                title = if (sources.signedIn) {
                    sources.accountProfile?.name?.takeIf { it.isNotBlank() } ?: strings.connectedStatus
                } else {
                    strings.notSignedInStatus
                },
                subtitle = if (sources.signedIn) {
                    sources.accountProfile?.handle?.takeIf { it.isNotBlank() } ?: strings.ytmSessionActive
                } else {
                    strings.signInYtmSettingsSubtitle
                },
                avatarUrl = if (sources.signedIn) sources.accountProfile?.avatarUrl else null,
                primaryText = primaryText,
                secondaryText = secondaryText,
                showChevron = false,
                onClick = if (sources.signedIn) null else sources.onSignIn,
            )
            if (sources.signedIn) {
                SettingsActionRow(
                    title = strings.signOut,
                    subtitle = strings.signOutDesc,
                    titleColor = destructiveColor,
                    secondaryText = secondaryText,
                    onClick = sources.onSignOut,
                )
            } else {
                SettingsActionRow(
                    title = strings.signInYtmTitle,
                    subtitle = strings.signInYtmDesc,
                    titleColor = primaryText,
                    secondaryText = secondaryText,
                    onClick = sources.onSignIn,
                )
            }
        }

        SettingsSectionId.SOURCES_HUB -> SourcesHubContent(
            settings = settings,
            signedIn = sources.signedIn,
            localTrackCount = sources.localTrackCount,
            localPermissionGranted = sources.localPermissionGranted,
            servers = sources.servers,
            serverDiagnostics = sources.serverDiagnostics,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onTogglePersonalOnlyMode = { enabled -> onUpdateSettings { it.copy(personalOnlyMode = enabled) } },
            onToggleJioSaavn = { enabled -> onUpdateSettings { it.copy(jioSaavnEnabled = enabled) } },
            onToggleAttributePersonalToYtm = { enabled ->
                onUpdateSettings { it.copy(attributePersonalToYtm = enabled) }
            },
            onToggleLocalMusic = { enabled -> onUpdateSettings { it.copy(localMusicEnabled = enabled) } },
            onRequestLocalPermission = sources.onRequestLocalPermission,
            onRescanLocalMusic = sources.onRescanLocalMusic,
            onProbeServerHealth = sources.onProbeServerHealth,
            onRunServerSpeedTest = sources.onRunServerSpeedTest,
            onRescanServer = sources.onRescanServer,
            onOpenServers = sources.onOpenServer,
            searchQuery = activeSearchQuery,
            localTracks = sources.localTracks,
            onPlayLocalTrack = sources.onPlayLocalTrack,
            localAvailableFolders = sources.localAvailableFolders,
            onToggleExcludeNonMusic = sources.onToggleExcludeNonMusic,
            onToggleLocalMusicFolder = sources.onToggleLocalMusicFolder,
            onAddLocalMusicFolder = sources.onAddLocalMusicFolder,
            onClearLocalMusicFolders = sources.onClearLocalMusicFolders,
        )

        SettingsSectionId.EXTENSIONS -> ExtensionsCategoryContent(
            coordinator = sources.extensionSessionCoordinator,
            onVerificationRequested = sources.onExtensionVerificationRequested,
            appLanguage = settings.appLanguage,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onDraggingChanged = onDraggingChanged,
        )

        SettingsSectionId.DOWNLOADS -> DownloadsCategoryContent(
            settings = settings,
            downloadStorageStats = downloads.downloadStorageStats,
            search = search,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            accentTint = accentTint,
            onUpdateSettings = onUpdateSettings,
            onOpenChoice = onOpenChoice,
            onRequestClearAllDownloads = onRequestClearAllDownloads,
            smartSyncStatus = downloads.smartSyncStatus,
            onTriggerSmartSync = downloads.onTriggerSmartSync,
            onCancelSmartSync = downloads.onCancelSmartSync,
            losslessUpgradeStatus = downloads.losslessUpgradeStatus,
            onUpdateDownloadsToFlac = downloads.onUpdateDownloadsToFlac,
            activeProvider = sources.activeProvider,
        )

        SettingsSectionId.PLAYBACK -> PlaybackCategoryContent(
            settings = settings,
            eco = ecoStrings,
            search = search,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            accentTint = accentTint,
            onUpdateSettings = onUpdateSettings,
            activeOutputDevice = playback.activeOutputDevice,
            onOpenEqualizerStudio = playback.onOpenEqualizerStudio,
        )

        SettingsSectionId.AI_MODELS -> SettingsAiModelsSection(
            settings = settings,
            hfModelsStatus = playback.hfModelsStatus,
            analysisCounts = playback.modelAnalysisCounts,
            hfModelsSyncing = playback.hfModelsSyncing,
            hfModelsMessage = playback.hfModelsMessage,
            search = search,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            accentTint = accentTint,
            onUpdateSettings = onUpdateSettings,
            onSyncHfModels = playback.onSyncHfModels,
            onDownloadHfModel = playback.onDownloadHfModel,
        )

        SettingsSectionId.ANDROID_AUTO -> AndroidAutoCategoryContent(
            settings = settings,
            eco = ecoStrings,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            accentTint = accentTint,
            onUpdateSettings = onUpdateSettings,
            previewTrack = ecosystem.previewTrack,
            previewLyrics = ecosystem.previewLyrics,
            previewIsPlaying = ecosystem.previewIsPlaying,
            previewPositionMsProvider = ecosystem.previewPositionMsProvider,
        )

        SettingsSectionId.SCROBBLING -> ScrobblingCategoryContent(
            eco = ecoStrings,
            scrobbleConfig = ecosystem.scrobbleConfig,
            lastFmStatus = ecosystem.lastFmStatus,
            listenBrainzStatus = ecosystem.listenBrainzStatus,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            accentTint = accentTint,
            onSaveScrobbleConfig = ecosystem.onSaveScrobbleConfig,
            onTestLastFm = ecosystem.onTestLastFm,
            onTestListenBrainz = ecosystem.onTestListenBrainz,
        )

        SettingsSectionId.CONTENT_PREFERENCES -> ContentPreferencesCategoryContent(
            settings = settings,
            search = search,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onUpdateSettings = onUpdateSettings,
        )

        SettingsSectionId.APPEARANCE -> AppearanceCategoryContent(
            settings = settings,
            search = search,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            accentTint = accentTint,
            onUpdateSettings = onUpdateSettings,
            onOpenChoice = onOpenChoice,
            onShowWelcomeScreen = {
                onUpdateSettings { it.copy(onboardingCompleted = false) }
                onBack()
            },
        )

        SettingsSectionId.PERFORMANCE -> PerformanceCategoryContent(
            settings = settings,
            supports120Hz = appearance.supports120Hz,
            search = search,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onUpdateSettings = onUpdateSettings,
        )

        SettingsSectionId.STORAGE -> StorageCategoryContent(
            settings = settings,
            downloadStorageStats = downloads.downloadStorageStats,
            search = search,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onUpdateSettings = onUpdateSettings,
            onOpenDownloads = onOpenDownloads,
            onClearMediaCache = downloads.onClearMediaCache,
            onClearImageCache = downloads.onClearImageCache,
        )

        SettingsSectionId.YOUR_DATA -> YourDataCategoryContent(
            settings = settings,
            eco = ecoStrings,
            statsSummary = ecosystem.statsSummary,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onUpdateSettings = onUpdateSettings,
            onOpenStats = ecosystem.onOpenStats,
        )

        SettingsSectionId.MISCELLANEOUS -> MiscellaneousCategoryContent(
            settings = settings,
            search = search,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onUpdateSettings = onUpdateSettings,
        )

        SettingsSectionId.DISCORD -> DiscordCategoryContent(
            settings = settings,
            discordConnected = ecosystem.discordConnected,
            discordStatus = ecosystem.discordStatus,
            search = search,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onUpdateSettings = onUpdateSettings,
            onOpenChoice = onOpenChoice,
            onRequestSignIn = onRequestDiscordSignIn,
            onSignOut = ecosystem.onClearDiscordToken,
            onReconnect = ecosystem.onReconnectDiscord,
        )

        SettingsSectionId.ACCOUNT -> AccountCategoryContent(
            signedIn = sources.signedIn,
            accountProfile = sources.accountProfile,
            installedVersionName = ecosystem.installedVersionName,
            updateInfo = ecosystem.updateInfo,
            checkingUpdates = ecosystem.checkingUpdates,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onSignIn = sources.onSignIn,
            onSignOut = sources.onSignOut,
            onCheckForUpdates = ecosystem.onCheckForUpdates,
            onDownloadUpdate = ecosystem.onDownloadUpdate,
            activeProvider = sources.activeProvider,
            providerAccounts = sources.providerAccounts,
            onSelectProvider = sources.onSelectProvider,
            onSignInProvider = sources.onSignInProvider,
            onSignOutProvider = sources.onSignOutProvider,
        )

        SettingsSectionId.WEAR_OS -> WearOsCategoryContent(
            strings = strings,
            wearStrings = wearStrings,
            connectedWearNodeNames = connectedWearNodeNames,
            cardBg = cardBg,
            dividerColor = dividerColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            accentTint = accentTint,
            onOpenWatchSync = ecosystem.onOpenWatchSync,
        )
    }
}

@Composable
private fun WearOsCategoryContent(
    strings: SonataStrings,
    wearStrings: WearStrings,
    connectedWearNodeNames: List<String>,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onOpenWatchSync: (() -> Unit)?,
) {
    val statusDetail = if (connectedWearNodeNames.isNotEmpty()) {
        strings.settingsV2.wearDataLayerActive(connectedWearNodeNames.joinToString(", "))
    } else {
        strings.settingsV2.wearNotPaired
    }
    val statusValue = connectedWearNodeNames.firstOrNull()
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
