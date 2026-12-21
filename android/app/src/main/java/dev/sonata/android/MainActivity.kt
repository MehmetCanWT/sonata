package dev.sonata.android

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.StrictMode
import android.provider.DocumentsContract
import java.util.Locale
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.size.Precision
import dev.sonata.android.backdrop.backdrops.LayerBackdrop
import dev.sonata.android.backdrop.backdrops.layerBackdrop
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.floatingtabbar.FloatingTabBar
import dev.sonata.android.floatingtabbar.FloatingTabBarInlineBehavior
import dev.sonata.android.floatingtabbar.rememberFloatingTabBarScrollConnection
import dev.sonata.android.ui.BAR_GUTTER
import dev.sonata.android.ui.screens.ListeningHistoryScreen
import dev.sonata.android.ui.BottomFadeScrim
import dev.sonata.android.ui.FLOATING_BAR_MAX_WIDTH
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataTheme
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.player.stepTrackLyricOffsetMs
import dev.sonata.android.ui.player.trackLyricOffsetStorageKey
import dev.sonata.android.ui.i18n.ecosystemStrings
import dev.sonata.android.ui.theme.LauncherIconManager
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.drawThemeAtmosphericBackdrop
import dev.sonata.android.ui.SystemBarIcons
import dev.sonata.android.ui.TopFadeBlur
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.SonataThumbnailInterceptor
import dev.sonata.android.ui.components.AddToPlaylistSheet
import dev.sonata.android.ui.components.HeldContextMenu
import dev.sonata.android.ui.components.HeldContextTarget
import dev.sonata.android.ui.components.SonataShareSheet
import dev.sonata.android.ui.components.SonataShareTarget
import dev.sonata.android.ui.components.TrackOptionsMenu
import dev.sonata.android.ui.components.UserMenuSheet
import dev.sonata.android.ui.components.WatchSessionSyncDialog
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.player.AudioControlsSheet
import dev.sonata.android.ui.player.AudioPipelineModal
import dev.sonata.android.ui.player.EqualizerStudioSheet
import dev.sonata.android.ui.player.SleepTimerSheet
import dev.sonata.android.ui.screens.ArtistReleaseItem
import dev.sonata.android.ui.screens.ArtistScreen
import dev.sonata.android.ui.screens.ArtistScreenData
import dev.sonata.android.ui.screens.ArtistSimilarItem
import dev.sonata.android.ui.screens.ArtistTrackItem
import dev.sonata.android.ui.screens.ConnectSheet
import dev.sonata.android.ui.screens.DownloadsManagerSheet
import dev.sonata.android.ui.screens.FollowedArtistsScreen
import dev.sonata.android.ui.screens.MoodCategoryScreen
import dev.sonata.android.ui.screens.RadioMixesScreen
import dev.sonata.android.ui.screens.ServersScreen
import dev.sonata.android.ui.screens.SettingsAppearanceBundle
import dev.sonata.android.ui.screens.SettingsDownloadsBundle
import dev.sonata.android.ui.screens.SettingsEcosystemBundle
import dev.sonata.android.ui.screens.SettingsPlaybackBundle
import dev.sonata.android.ui.screens.SettingsSourcesBundle
import dev.sonata.android.ui.screens.SonataSettingsScreen
import dev.sonata.android.ui.screens.StatsScreen
import dev.sonata.android.ui.wear.SonataWearApp
import dev.sonata.android.ui.wear.isWatchDevice
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidTrack
import java.io.File


data class WidgetLaunchEvent(val openNowPlaying: Boolean = false)

class MainActivity : ComponentActivity() {
    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val widgetLaunchFlow = MutableStateFlow<WidgetLaunchEvent?>(null)

    private fun dispatchWidgetLaunchIntent(intent: Intent?) {
        if (intent == null) return
        val openNowPlaying = intent.getBooleanExtra(
            dev.sonata.android.widget.SonataWidgetActionReceiver.EXTRA_OPEN_NOW_PLAYING,
            false,
        )
        if (openNowPlaying) {
            widgetLaunchFlow.value = WidgetLaunchEvent(openNowPlaying = true)
            intent.removeExtra(dev.sonata.android.widget.SonataWidgetActionReceiver.EXTRA_OPEN_NOW_PLAYING)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchWidgetLaunchIntent(intent)
        if (dev.sonata.android.ui.components.ExtensionVerificationBrowser.receive(intent.data)) intent.data = null
        if (dev.sonata.android.discord.DiscordOAuth.receiveCallback(intent.data)) intent.data = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dispatchWidgetLaunchIntent(intent)
        if (dev.sonata.android.ui.components.ExtensionVerificationBrowser.receive(intent.data)) intent.data = null
        if (dev.sonata.android.discord.DiscordOAuth.receiveCallback(intent.data)) intent.data = null
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build(),
            )
        }
        SingletonImageLoader.setSafe { appCtx ->
            ImageLoader.Builder(appCtx)
                .components {
                    add(
                        OkHttpNetworkFetcherFactory(
                            callFactory = {
                                OkHttpClient.Builder()
                                    .dispatcher(
                                        Dispatcher().apply {
                                            maxRequests = 32
                                            maxRequestsPerHost = 12
                                        },
                                    )
                                    .addInterceptor { chain ->
                                        val req = chain.request()
                                        val res = chain.proceed(req)
                                        val finalPath = res.request.url.encodedPath
                                        if (finalPath.contains("d41d8cd98f00b204e9800998ecf8427e", ignoreCase = true) ||
                                            finalPath.contains("/images/cover//")
                                        ) {
                                            val protocol = res.protocol
                                            res.close()
                                            okhttp3.Response.Builder()
                                                .request(req)
                                                .protocol(protocol)
                                                .code(404)
                                                .message("Placeholder cover rejected")
                                                .body(ByteArray(0).toResponseBody(null))
                                                .build()
                                        } else {
                                            res
                                        }
                                    }
                                    .build()
                            },
                        ),
                    )
                    add(SonataThumbnailInterceptor)
                }
                .memoryCache {
                    MemoryCache.Builder()
                        .maxSizePercent(appCtx, 0.25)
                        .strongReferencesEnabled(true)
                        .build()
                }
                .diskCache {
                    DiskCache.Builder()
                        .directory(File(appCtx.cacheDir, "image_cache"))
                        .maxSizeBytes(200L * 1024L * 1024L)
                        .build()
                }
                .crossfade(false)
                .precision(Precision.INEXACT)
                .allowHardware(true)
                .build()
        }
        if (!isWatchDevice(this)) {
            enableEdgeToEdge()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            SonataApp(
                widgetLaunchFlow = widgetLaunchFlow,
                onConsumeWidgetLaunch = { widgetLaunchFlow.value = null },
            )
        }
    }
}


private class StateFlowSlice<T>(
    val flow: Flow<T>,
    val initial: T,
)

private fun <S, T> StateFlow<S>.slice(selector: (S) -> T): StateFlowSlice<T> =
    StateFlowSlice(
        flow = map(selector).distinctUntilChanged(),
        initial = selector(value),
    )

@Composable
private fun <S, T> StateFlow<S>.collectSliceAsStateWithLifecycle(
    selector: (S) -> T,
): State<T> {
    val sliced = remember(this) { slice(selector) }
    return sliced.flow.collectAsStateWithLifecycle(initialValue = sliced.initial)
}

@Composable
fun SonataApp(
    vm: SonataViewModel = viewModel<SonataSessionOwner>().model,
    widgetLaunchFlow: StateFlow<WidgetLaunchEvent?> = MutableStateFlow(null),
    onConsumeWidgetLaunch: () -> Unit = {},
) {
    val context = LocalContext.current
    if (remember(context) { isWatchDevice(context) }) {
        SonataWearApp(vm = vm)
        return
    }
    val settings by vm.settings.collectAsStateWithLifecycle()
    val pendingDiscordOAuth by dev.sonata.android.discord.DiscordOAuth.pendingCallbackUri.collectAsStateWithLifecycle()
    LaunchedEffect(pendingDiscordOAuth) {
        val cb = pendingDiscordOAuth ?: return@LaunchedEffect
        dev.sonata.android.discord.DiscordOAuth.pendingCallbackUri.value = null
        vm.handleDiscordOAuthCallback(cb)
    }
    val isPlayingForCar by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    dev.sonata.android.ui.CarScreenOnEffect(
        switchOn = settings.carScreenOnEnabled,
        markedKey = settings.carDeviceKey,
        isPlaying = isPlayingForCar,
    )
    val supports120Hz by vm.ecosystemState.collectSliceAsStateWithLifecycle { it.supports120Hz }

    LaunchedEffect(settings.fpsLimit, supports120Hz) {
        val activity = context as? ComponentActivity ?: return@LaunchedEffect
        runCatching {
            val window = activity.window
            val params = window.attributes
            val currentDisplay = activity.display
            val currentMode = currentDisplay?.mode
            val modes = currentDisplay?.supportedModes
            val sameResModes = if (currentMode != null && modes != null) {
                modes.filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }.ifEmpty { modes.toList() }
            } else {
                modes?.toList().orEmpty()
            }
            val maxRefresh = sameResModes.maxOfOrNull { it.refreshRate }
                ?: if (supports120Hz) 120f else 60f
            val requestedCap = when {
                settings.fpsLimit <= 60 -> 60f
                settings.fpsLimit <= 90 -> 90f.coerceAtMost(maxRefresh)
                else -> maxRefresh
            }
            val bestMode = sameResModes
                .filter { it.refreshRate <= requestedCap + 1.5f }
                .maxByOrNull { it.refreshRate }
                ?: sameResModes.minByOrNull { kotlin.math.abs(it.refreshRate - requestedCap) }
            val resolvedHz = bestMode?.refreshRate ?: requestedCap
            params.preferredRefreshRate = resolvedHz
            if (bestMode != null) {
                params.preferredDisplayModeId = bestMode.modeId
            }
            window.attributes = params
        }
    }
    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
    val darkTheme = settings.isDarkActive(systemDark)
    val amoled = darkTheme
    val resolvedDesign = settings.resolvedDesignTheme()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, settings.designTheme) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                LauncherIconManager.syncLauncherIconAsync(context, settings.resolvedDesignTheme())
                vm.checkpointStatsDb()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    SonataTheme(
        darkTheme = darkTheme,
        amoled = amoled,
        designTheme = resolvedDesign,
        appLanguage = settings.appLanguage,
        materialDynamicColor = settings.materialDynamicColor,
        materialCustomSeedArgb = settings.materialCustomSeedArgb,
        materialCustomSecondaryArgb = settings.materialCustomSecondaryArgb,
        materialCustomTertiaryArgb = settings.materialCustomTertiaryArgb,
        materialPaletteStyle = settings.materialPaletteStyle,
    ) {
        SystemBarIcons(dark = !darkTheme)
        val themeTokens = LocalLunariaColors.current
        val paintBackdrop: ContentDrawScope.() -> Unit = remember(
            themeTokens.pageBackdropBrush,
            themeTokens.designTheme,
            themeTokens.isDark,
            themeTokens.petalLavender,
            themeTokens.lunarMist,
        ) {
            {
                drawRect(brush = themeTokens.pageBackdropBrush)
                drawThemeAtmosphericBackdrop(
                    designTheme = themeTokens.designTheme,
                    isDark = themeTokens.isDark,
                    accent = themeTokens.petalLavender,
                    mist = themeTokens.lunarMist,
                )
                drawContent()
            }
        }
        val appBackdrop = rememberLayerBackdrop(onDraw = paintBackdrop)
        val glassEnabled = settings.liquidGlassEnabled && isGlassSupported()
        val downloadedRecords by vm.downloads.collectAsStateWithLifecycle()
        val downloadedTrackIds = remember(downloadedRecords) {
            downloadedRecords.mapTo(HashSet(downloadedRecords.size)) { it.videoId }
        }
        val rootLibraryState by vm.libraryState.collectAsStateWithLifecycle()
        val toggleTrackLike = remember(vm) {
            { trackId: String -> vm.toggleStarTrack(trackId) }
        }

        CompositionLocalProvider(
            LocalLiquidGlassEnabled provides glassEnabled,
            LocalGlassPerformance provides settings.glassPerformance,
            LocalReduceDynamicBlur provides settings.reduceDynamicBlur,
            LocalReduceAnimation provides settings.reduceAnimation,
            LocalAnimatedArtwork provides settings.animatedArtwork,
            LocalAppBackdrop provides appBackdrop,
            LocalDownloadedTrackIds provides downloadedTrackIds,
            LocalLikedTrackIds provides rootLibraryState.likedTrackIds,
            LocalOnToggleTrackLike provides toggleTrackLike,
        ) {
            SonataAppContent(
                settings = settings,
                appBackdrop = appBackdrop,
                vm = vm,
                widgetLaunchFlow = widgetLaunchFlow,
                onConsumeWidgetLaunch = onConsumeWidgetLaunch,
            )
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SonataAppContent(
    settings: SonataSettingsState,
    appBackdrop: LayerBackdrop,
    vm: SonataViewModel,
    widgetLaunchFlow: StateFlow<WidgetLaunchEvent?>,
    onConsumeWidgetLaunch: () -> Unit,
) {
    val context = LocalContext.current
    val strings = LocalSonataStrings.current
    val navState by vm.navigationState.collectAsStateWithLifecycle()
    val collectionBrowseId by vm.collectionDetailState.collectSliceAsStateWithLifecycle { it.collectionBrowseId }
    val collectionOpen by vm.collectionDetailState.collectSliceAsStateWithLifecycle { it.collectionTitle != null }
    val moodCategoryOpen by vm.homeExploreState.collectSliceAsStateWithLifecycle { it.moodCategoryTitle != null }
    val artistOpen by vm.collectionDetailState.collectSliceAsStateWithLifecycle { it.artistPage != null || it.artistLoading }
    val hasActiveTrack by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack != null }
    val hasAddToPlaylistTargets by vm.libraryState.collectSliceAsStateWithLifecycle { it.addToPlaylistTargets.isNotEmpty() }
    val hasActiveConnectPeer by vm.connectState.collectSliceAsStateWithLifecycle { it.activePeer != null }
    var showNowPlaying by rememberSaveable { mutableStateOf(false) }
    val pendingWidgetLaunch by widgetLaunchFlow.collectAsStateWithLifecycle()
    LaunchedEffect(pendingWidgetLaunch, hasActiveTrack) {
        val event = pendingWidgetLaunch ?: return@LaunchedEffect
        if (event.openNowPlaying && hasActiveTrack) {
            showNowPlaying = true
            onConsumeWidgetLaunch()
        }
    }
    var showAllMoods by remember { mutableStateOf(false) }
    var activePersonalMixId by remember { mutableStateOf<String?>(null) }
    var showListeningHistory by rememberSaveable { mutableStateOf(false) }
    var showFollowedArtists by rememberSaveable { mutableStateOf(false) }
    var showUserMenu by remember { mutableStateOf(false) }
    var showWatchSyncDialog by remember { mutableStateOf(false) }
    var showDownloadsSheet by remember { mutableStateOf(false) }
    var showAudioOutputSheet by remember { mutableStateOf(false) }
    var showAudioPipeline by remember { mutableStateOf(false) }
    var showEqualizerStudio by remember { mutableStateOf(false) }
    var showSleepTimer by remember { mutableStateOf(false) }
    var showAudioControls by remember { mutableStateOf(false) }
    var showEditPlaylistDialog by remember { mutableStateOf(false) }
    var pendingDeletePlaylist by remember { mutableStateOf<HeldContextTarget.AlbumOrPlaylistCard?>(null) }
    var isReorderingCollection by remember(collectionBrowseId) { mutableStateOf(false) }
    var detailSearchActive by remember(collectionBrowseId) { mutableStateOf(false) }
    var detailSearchQuery by remember(collectionBrowseId) { mutableStateOf("") }
    var detailSortOrder by remember(collectionBrowseId) { mutableStateOf(DetailTrackSortOrder.DEFAULT) }
    var trackOptionsTarget by remember { mutableStateOf<TrackMenuRequest?>(null) }
    var heldContextTarget by remember { mutableStateOf<HeldContextTarget?>(null) }
    var shareTarget by remember { mutableStateOf<SonataShareTarget?>(null) }
    var collectionPickerMeta by remember { mutableStateOf<HeldContextTarget.AlbumOrPlaylistCard?>(null) }
    var pendingAddToPlaylistBrowseId by remember { mutableStateOf<String?>(null) }
    var visiblePlaylistStatus by remember { mutableStateOf<String?>(null) }
    var visiblePlaylistStatusIsError by remember { mutableStateOf(false) }
    val tabBackStack = remember { mutableStateListOf<AndroidTab>() }
    val navigateToTab: (AndroidTab) -> Unit = { target ->
        val currentTab = vm.navigationState.value.activeTab
        if (target != AndroidTab.Radio) {
            activePersonalMixId = null
        }
        if (target != currentTab) {
            if (target == AndroidTab.Home) {
                tabBackStack.clear()
            } else if (currentTab != AndroidTab.Home) {
                tabBackStack.remove(target)
                tabBackStack.add(currentTab)
            }
        }
        vm.selectTab(target)
    }

    val localAudioPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            vm.scanLocalMusic()
        }
    }
    val requestLocalAudioPermission: () -> Unit = {
        localAudioPermissionLauncher.launch(
            dev.sonata.android.data.LocalMusicScanner.requiredReadAudioPermission(),
        )
    }
    val addLocalFolderLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            val folderPath = dev.sonata.android.data.LocalMusicScanner.folderPathFromTreeDocumentId(docId)
            if (folderPath != null) {
                vm.updateSettings { current ->
                    val clean = dev.sonata.android.data.LocalMusicScanner.normalizeFolderPath(folderPath)
                    val exists = current.localMusicFolders.any { it.equals(clean, ignoreCase = true) }
                    val updated = if (exists) current.localMusicFolders else current.localMusicFolders + clean
                    current.copy(localMusicFolders = updated)
                }
            }
        }
    }

    val homeListState = rememberLazyListState()
    val exploreListState = rememberLazyListState()
    // Prepare the next row of static Mix covers without retaining rows behind the viewport.
    val radioListState = rememberLazyListState(
        cacheWindow = remember { LazyLayoutCacheWindow(ahead = 320.dp, behind = 0.dp) },
    )
    val libraryListState = rememberLazyListState()
    val searchListState = rememberLazyListState()
    val collectionListState = rememberLazyListState()
    val moodCategoryListState = rememberLazyListState()

    val navBarScroll = rememberFloatingTabBarScrollConnection(
        initialIsInline = false,
        scrollThreshold = 42.dp,
        inlineBehavior = FloatingTabBarInlineBehavior.OnScrollDown,
    )

    val statusTopPadding = rememberSafeTopInset() + 8.dp
    val topBarHeight = statusTopPadding + TopBarContentHeight
    // Fixed bottom inset keyed only on activeTrack presence so FloatingTabBar collapse/expand
    // never triggers full LazyColumn relayout mid-fling.
    val navBottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomBarInset = navBottomPadding +
        (if (hasActiveTrack) 144.dp else 92.dp) +
        (if (hasActiveConnectPeer) 42.dp else 0.dp)

    val hasOverlayOpen = showNowPlaying ||
        showUserMenu ||
        showFollowedArtists ||
        showDownloadsSheet ||
        showAudioOutputSheet ||
        showAudioPipeline ||
        showEqualizerStudio ||
        showSleepTimer ||
        showAudioControls ||
        trackOptionsTarget != null ||
        heldContextTarget != null ||
        hasAddToPlaylistTargets ||
        navState.showSettingsSheet ||
        navState.showProviderSignInPicker ||
        navState.showStatsScreen ||
        navState.showConnectSheet ||
        artistOpen

    LaunchedEffect(navState.personalOnlyMode, navState.activeTab) {
        if (navState.personalOnlyMode && navState.activeTab == AndroidTab.Explore) {
            navigateToTab(AndroidTab.Home)
        }
    }

    PendingAddToPlaylistEffect(
        vm = vm,
        pendingAddToPlaylistBrowseId = pendingAddToPlaylistBrowseId,
        onClearPending = { pendingAddToPlaylistBrowseId = null },
        onShowPlaylistStatus = { msg, isError ->
            visiblePlaylistStatus = msg
            visiblePlaylistStatusIsError = isError
        },
    )

    LaunchedEffect(visiblePlaylistStatus) {
        if (!visiblePlaylistStatus.isNullOrBlank()) {
            delay(if (visiblePlaylistStatusIsError) 2800L else 2000L)
            visiblePlaylistStatus = null
            visiblePlaylistStatusIsError = false
        }
    }

    if (trackOptionsTarget != null &&
        heldContextTarget == null &&
        !hasAddToPlaylistTargets &&
        !showNowPlaying &&
        !navState.showSettingsSheet
    ) {
        BackHandler { trackOptionsTarget = null }
    }

    if (showUserMenu &&
        heldContextTarget == null &&
        !hasAddToPlaylistTargets &&
        !showNowPlaying &&
        !navState.showSettingsSheet
    ) {
        BackHandler { showUserMenu = false }
    }

    if (navState.showProviderSignInPicker &&
        !showNowPlaying &&
        !navState.showLoginSheet
    ) {
        BackHandler { vm.dismissProviderSignInPicker() }
    }

    if (activePersonalMixId != null &&
        navState.activeTab == AndroidTab.Radio &&
        !collectionOpen &&
        !moodCategoryOpen &&
        !showAllMoods &&
        !showListeningHistory &&
        !hasOverlayOpen
    ) {
        BackHandler { activePersonalMixId = null }
    }

    SonataBackHandlerHost(
        vm = vm,
        hasOverlayOpen = hasOverlayOpen,
        collectionOpen = collectionOpen,
        moodCategoryOpen = moodCategoryOpen,
        showAllMoods = showAllMoods,
        showListeningHistory = showListeningHistory,
        activeTab = navState.activeTab,
        tabBackStack = tabBackStack,
        onCloseListeningHistory = { showListeningHistory = false },
        onCloseAllMoods = { showAllMoods = false },
    )

    val onboardingAuthState by vm.authState.collectAsStateWithLifecycle()
    var onboardingPendingSignIn by rememberSaveable { mutableStateOf(false) }
    var onboardingStep by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(
        onboardingAuthState.signedIn,
        navState.showLoginSheet,
        onboardingPendingSignIn,
        settings.onboardingCompleted,
    ) {
        if (onboardingPendingSignIn) {
            if (onboardingAuthState.signedIn) {
                if (!settings.onboardingCompleted) {
                    vm.updateSettings { it.copy(onboardingCompleted = true) }
                }
                onboardingPendingSignIn = false
                onboardingStep = 0
            } else if (!navState.showLoginSheet) {
                onboardingPendingSignIn = false
            }
        }
    }

    if (navState.showLoginSheet) {
        LoginScreenHost(vm = vm)
        return
    }

    if (!settings.onboardingCompleted) {
        dev.sonata.android.ui.screens.OnboardingScreen(
            initialDisplayName = settings.userDisplayName,
            initialStep = onboardingStep,
            onStepChange = { onboardingStep = it },
            onCompleteWithSignIn = { displayName ->
                vm.updateSettings { it.copy(userDisplayName = displayName.trim(), personalOnlyMode = false) }
                if (onboardingAuthState.signedIn) {
                    onboardingStep = 0
                    vm.updateSettings { it.copy(onboardingCompleted = true) }
                } else {
                    onboardingStep = 1
                    onboardingPendingSignIn = true
                    vm.openLoginSheet(uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC)
                }
            },
            onCompleteWithLocalMode = { displayName ->
                onboardingStep = 0
                vm.updateSettings {
                    it.copy(
                        userDisplayName = displayName.trim(),
                        personalOnlyMode = true,
                        onboardingCompleted = true,
                    )
                }
            },
            onCompleteWithProviderSignIn = { displayName, provider ->
                vm.updateSettings { it.copy(userDisplayName = displayName.trim(), personalOnlyMode = false) }
                val alreadyConnected = onboardingAuthState.providerAccounts.any {
                    it.provider == provider && it.signedIn
                }
                if (alreadyConnected) {
                    onboardingStep = 0
                    vm.switchActiveProvider(provider)
                    vm.updateSettings { it.copy(onboardingCompleted = true) }
                } else {
                    onboardingStep = 1
                    onboardingPendingSignIn = true
                    vm.openLoginSheet(provider)
                }
            },
            onSkipSignIn = { displayName ->
                onboardingStep = 0
                vm.updateSettings { it.copy(userDisplayName = displayName.trim(), onboardingCompleted = true) }
            },
        )
        return
    }

    if (showDownloadsSheet) {
        val downloads by vm.downloads.collectAsStateWithLifecycle()
        val activeDownloads by vm.activeDownloads.collectAsStateWithLifecycle()
        val downloadsTotalBytes by vm.downloadsTotalBytes.collectAsStateWithLifecycle()
        val smartSyncStatus by vm.smartSyncStatus.collectAsStateWithLifecycle()
        DownloadsManagerSheet(
            downloads = downloads,
            activeDownloads = activeDownloads,
            totalBytes = downloadsTotalBytes,
            wifiOnly = settings.wifiOnlyDownloads,
            exportToMusic = settings.exportDownloads,
            onToggleWifiOnly = { vm.updateSettings { it.copy(wifiOnlyDownloads = !it.wifiOnlyDownloads) } },
            onToggleExportToMusic = { vm.updateSettings { it.copy(exportDownloads = !it.exportDownloads) } },
            onPlayOfflineTrack = { rec ->
                vm.playDownloadedTrack(rec)
                showDownloadsSheet = false
            },
            onPlayAllOffline = {
                downloads.firstOrNull()?.let { first ->
                    vm.playDownloadedTrack(first)
                    showDownloadsSheet = false
                }
            },
            onCancelActiveDownload = vm::cancelDownload,
            onRemoveDownload = vm::removeDownload,
            onClearAllDownloads = vm::clearAllDownloads,
            onDismiss = { showDownloadsSheet = false },
            smartSyncEnabled = settings.smartOfflineSyncEnabled,
            smartSyncStorageLimitGb = settings.smartSyncStorageLimitGb,
            smartSyncStatus = smartSyncStatus,
            onTriggerSmartSync = { vm.triggerSmartOfflineSync(manual = true) },
            onCancelSmartSync = vm::cancelSmartOfflineSync,
        )
    }

    if (showAudioOutputSheet) {
        val outputDevice by vm.activeOutputDevice.collectAsStateWithLifecycle()
        val pipelineInfo by vm.audioPipelineInfo.collectAsStateWithLifecycle()
        val connectState by vm.connectState.collectAsStateWithLifecycle()
        dev.sonata.android.ui.player.AudioOutputSheet(
            userDisplayName = settings.userDisplayName,
            activeOutputDevice = outputDevice,
            audioPipelineInfo = pipelineInfo,
            connectState = connectState,
            appLanguage = settings.appLanguage,
            onOpenConnectSheet = {
                showAudioOutputSheet = false
                vm.openConnectSheet()
            },
            onConnectPaired = vm::connectPairedDevice,
            onDisconnectConnect = vm::disconnectConnectDevice,
            onSetConnectVolume = vm::setConnectRemoteVolume,
            onOpenAudioPipeline = {
                showAudioOutputSheet = false
                showAudioPipeline = true
            },
            onDismiss = { showAudioOutputSheet = false },
        )
    }

    if (showAudioPipeline) {
        val audioPipelineInfo by vm.audioPipelineInfo.collectAsStateWithLifecycle()
        AudioPipelineModal(
            info = audioPipelineInfo,
            onDismiss = { showAudioPipeline = false },
            onOpenEqualizerStudio = {
                showAudioPipeline = false
                showEqualizerStudio = true
            },
        )
    }

    if (showSleepTimer) {
        val sleepTimerRemaining by vm.sleepTimerRemainingMinutes.collectAsStateWithLifecycle()
        SleepTimerSheet(
            remainingMinutes = sleepTimerRemaining,
            onSelectMinutes = { mins ->
                vm.setSleepTimer(mins)
                showSleepTimer = false
            },
            onDismiss = { showSleepTimer = false },
        )
    }

    if (showAudioControls) {
        AudioControlsSheet(
            speed = settings.playbackSpeed,
            skipSilence = settings.skipSilenceEnabled,
            onSpeedChange = { speed -> vm.updateSettings { it.copy(playbackSpeed = speed) } },
            onSkipSilenceToggle = { enabled -> vm.updateSettings { it.copy(skipSilenceEnabled = enabled) } },
            onDismiss = { showAudioControls = false },
            onOpenEqualizerStudio = {
                showAudioControls = false
                showEqualizerStudio = true
            },
        )
    }

    if (showEqualizerStudio) {
        val eqPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
        EqualizerStudioSheet(
            settings = settings,
            isPlaying = eqPlaying,
            onUpdateEqualizer = vm::updateEqualizerState,
            onApplyPreset = vm::applyEqPreset,
            onImportAutoEq = vm::importAutoEqProfile,
            onUpdateSettings = vm::updateSettings,
            onResetEqualizer = vm::resetEqualizer,
            onSetSpectrumActive = vm::setEqSpectrumActive,
            onReadSpectrum = vm::readEqSpectrum,
            onDismiss = { showEqualizerStudio = false },
        )
    }

    if (showEditPlaylistDialog && !collectionBrowseId.isNullOrBlank()) {
        EditPlaylistDialogHost(
            vm = vm,
            onDismiss = { showEditPlaylistDialog = false },
        )
    }

    pendingDeletePlaylist?.let { deleteTarget ->
        val dialogTokens = LocalLunariaColors.current
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDeletePlaylist = null },
            containerColor = dialogTokens.eclipseSurface,
            title = {
                Text(
                    text = strings.deletePlaylistConfirmTitle,
                    color = dialogTokens.onSurfacePrimary,
                )
            },
            text = {
                Text(
                    text = strings.deletePlaylistConfirmMessage(deleteTarget.title),
                    color = dialogTokens.onSurfaceSecondary,
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        vm.deletePlaylist(deleteTarget.browseId, deleteTarget.title)
                        pendingDeletePlaylist = null
                    },
                ) {
                    Text(strings.deleteAction, color = dialogTokens.destructive)
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingDeletePlaylist = null }) {
                    Text(strings.cancel, color = dialogTokens.onSurfaceSecondary)
                }
            },
        )
    }

    UpdateAvailableDialogHost(vm = vm)
    ExtensionVerificationDialogHost(vm = vm)

    val artistWindowBg = MaterialTheme.colorScheme.background
    val artistBackdrop = rememberLayerBackdrop {
        drawRect(artistWindowBg)
        drawContent()
    }
    val mixDetailBackdrop = rememberLayerBackdrop {
        drawRect(artistWindowBg)
        drawContent()
    }
    val mixDetailOpen = activePersonalMixId != null &&
        navState.activeTab == AndroidTab.Radio &&
        !collectionOpen &&
        !moodCategoryOpen &&
        !showAllMoods &&
        !showListeningHistory
    val activeOverlayBackdrop = when {
        artistOpen -> artistBackdrop
        mixDetailOpen -> mixDetailBackdrop
        else -> appBackdrop
    }

    val openTrackHeldMenu: (AndroidTrack, Int?, Rect?) -> Unit = { track, trackNumber, bounds ->
        val coverUrl = vm.collectionDetailState.value.collectionCoverUrl
        val resolvedTrack = if (track.thumbnailUrl.isNullOrBlank() && !coverUrl.isNullOrBlank()) {
            track.copy(thumbnailUrl = coverUrl)
        } else {
            track
        }
        heldContextTarget = HeldContextTarget.TrackRow(
            track = resolvedTrack,
            trackNumber = trackNumber,
            isExplicit = resolvedTrack.isExplicit,
            anchorBounds = bounds,
        )
    }
    val openCardHeldMenu: (AndroidHomeCard, String?, Boolean, Rect?) -> Unit = { card, eyebrow, isTopPickTall, bounds ->
        val cardTrack = card.track
        if (cardTrack != null && (card.kind == AndroidHomeCardKind.SONG || card.kind == AndroidHomeCardKind.VIDEO)) {
            heldContextTarget = HeldContextTarget.TrackRow(
                track = cardTrack,
                isExplicit = cardTrack.isExplicit,
                anchorBounds = bounds,
            )
        } else {
            heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                browseId = card.id,
                title = card.title,
                subtitle = card.subtitle,
                coverUrl = card.thumbnailUrl,
                isAlbum = card.kind == AndroidHomeCardKind.ALBUM,
                eyebrow = eyebrow,
                isTopPickTall = isTopPickTall,
                anchorBounds = bounds,
            )
        }
    }

    val themeTokens = LocalLunariaColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(themeTokens.pageBackdropBrush),
    ) {
        // Scrollable backdrop source sampled by sibling floating Liquid Glass overlays
        // (ArtistScreen renders as its own sibling outside appBackdrop so floating Liquid Glass never cycles).
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(appBackdrop),
        ) {
            val topPad = when {
                collectionOpen || moodCategoryOpen -> topBarHeight + 8.dp
                navState.activeTab == AndroidTab.Search && !showAllMoods && !showListeningHistory -> topBarHeight + 10.dp
                themeTokens.isBasic -> topBarHeight + 4.dp
                else -> statusTopPadding + 8.dp
            }
            val contentPadding = PaddingValues(top = topPad, bottom = bottomBarInset)

            when {
                collectionOpen -> DetailScreenHost(
                    vm = vm,
                    settings = settings,
                    listState = collectionListState,
                    contentPadding = contentPadding,
                    navBarScroll = navBarScroll,
                    isReorderingCollection = isReorderingCollection,
                    searchQuery = detailSearchQuery,
                    sortOrder = detailSortOrder,
                    onExitReordering = { isReorderingCollection = false },
                    onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                    onTrackLongClick = { track, trackNum, bounds -> openTrackHeldMenu(track, trackNum, bounds) },
                    onMoreOptions = { target -> heldContextTarget = target },
                )

                moodCategoryOpen -> MoodCategoryHost(
                    vm = vm,
                    contentPadding = contentPadding,
                    listState = moodCategoryListState,
                    navBarScroll = navBarScroll,
                    onCardLongClick = openCardHeldMenu,
                    onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                    onTrackLongClick = { track, idx, bounds -> openTrackHeldMenu(track, idx, bounds) },
                    onOpenVideoNowPlaying = { showNowPlaying = true },
                )

                showAllMoods -> AllMoodsHost(
                    vm = vm,
                    animatedArtwork = settings.animatedArtwork,
                    contentPadding = PaddingValues(top = topBarHeight + 8.dp, bottom = bottomBarInset),
                    navBarScroll = navBarScroll,
                    onCloseAllMoods = { showAllMoods = false },
                )

                showListeningHistory -> ListeningHistoryHost(
                    vm = vm,
                    contentPadding = PaddingValues(top = topBarHeight + 8.dp, bottom = bottomBarInset),
                    navBarScroll = navBarScroll,
                    onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                    onTrackLongClick = { track, idx, bounds ->
                        heldContextTarget = HeldContextTarget.TrackRow(
                            track = track,
                            trackNumber = idx,
                            isExplicit = track.isExplicit,
                            fromLastPlayed = true,
                            anchorBounds = bounds,
                        )
                    },
                )

                else -> {
                    val tabStateHolder = rememberSaveableStateHolder()
                    tabStateHolder.SaveableStateProvider(key = navState.activeTab) {
                        when (navState.activeTab) {
                            AndroidTab.Home -> HomeTabHost(
                                vm = vm,
                                settings = settings,
                                listState = homeListState,
                                contentPadding = contentPadding,
                                navBarScroll = navBarScroll,
                                onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                                onTrackLongClick = { track, bounds -> openTrackHeldMenu(track, null, bounds) },
                                onLastPlayedTrackLongClick = { track, bounds ->
                                    heldContextTarget = HeldContextTarget.TrackRow(
                                        track = track,
                                        trackNumber = null,
                                        isExplicit = track.isExplicit,
                                        fromLastPlayed = true,
                                        anchorBounds = bounds,
                                    )
                                },
                                onCardLongClick = openCardHeldMenu,
                                onPlaylistLongClick = { playlist, bounds ->
                                    heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                                        browseId = playlist.id,
                                        title = playlist.name,
                                        subtitle = strings.playlistLabel,
                                        coverUrl = playlist.thumbnailUrl,
                                        isAlbum = false,
                                        eyebrow = strings.playlistLabel.uppercase(),
                                        isTopPickTall = false,
                                        anchorBounds = bounds,
                                    )
                                },
                                onPinnedLongClick = { entry, bounds ->
                                    heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                                        browseId = entry.id,
                                        title = entry.title,
                                        subtitle = entry.subtitle,
                                        coverUrl = entry.coverUrl,
                                        isAlbum = entry.isAlbum,
                                        eyebrow = dev.sonata.android.ui.i18n.localizeKindLabel(entry.kindLabel, strings).uppercase(),
                                        isTopPickTall = false,
                                        anchorBounds = bounds,
                                    )
                                },
                                onShowAllMoods = { showAllMoods = true },
                                onOpenVideoNowPlaying = { showNowPlaying = true },
                            )

                            AndroidTab.Explore -> ExploreTabHost(
                                vm = vm,
                                settings = settings,
                                listState = exploreListState,
                                contentPadding = contentPadding,
                                navBarScroll = navBarScroll,
                                onCardLongClick = { card, bounds -> openCardHeldMenu(card, null, false, bounds) },
                                onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                                onTrackLongClick = { track, idx, bounds -> openTrackHeldMenu(track, idx, bounds) },
                                onOpenVideoNowPlaying = { showNowPlaying = true },
                            )

                            AndroidTab.Radio -> {
                                TrackScrollActivity(radioListState)
                                RadioTabHost(
                                    vm = vm,
                                    settings = settings,
                                    contentPadding = contentPadding,
                                    listState = radioListState,
                                    navBarScroll = navBarScroll,
                                    selectedMixId = null,
                                    onSelectedMixIdChange = { activePersonalMixId = it },
                                    onCardLongClick = { card, bounds -> openCardHeldMenu(card, strings.radioMixEyebrow, false, bounds) },
                                )
                            }

                            AndroidTab.Library -> LibraryTabHost(
                                vm = vm,
                                settings = settings,
                                listState = libraryListState,
                                contentPadding = contentPadding,
                                navBarScroll = navBarScroll,
                                onPlaylistLongClick = { playlist, bounds ->
                                    heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                                        browseId = playlist.id,
                                        title = playlist.name,
                                        subtitle = if (playlist.id == SonataViewModel.DOWNLOADS_PLAYLIST_ID) strings.offlineLibrary else strings.playlistLabel,
                                        coverUrl = playlist.thumbnailUrl,
                                        isAlbum = false,
                                        eyebrow = strings.playlistLabel.uppercase(),
                                        isTopPickTall = false,
                                        anchorBounds = bounds,
                                    )
                                },
                                onRequestLocalPermission = requestLocalAudioPermission,
                                onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                                onTrackLongClick = { track, bounds -> openTrackHeldMenu(track, null, bounds) },
                            )

                            AndroidTab.Search -> SearchTabHost(
                                vm = vm,
                                settings = settings,
                                listState = searchListState,
                                contentPadding = contentPadding,
                                navBarScroll = navBarScroll,
                                onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                                onTrackLongClick = { track, bounds -> openTrackHeldMenu(track, null, bounds) },
                            )
                        }
                    }
                }
            }
        }

        // Full-screen Personal Mix Detail rendered as a sibling outside appBackdrop (never nests layerBackdrops)
        if (mixDetailOpen && !artistOpen) {
            PersonalMixDetailHost(
                vm = vm,
                settings = settings,
                mixId = activePersonalMixId!!,
                backdrop = mixDetailBackdrop,
                contentPadding = PaddingValues(top = 0.dp, bottom = bottomBarInset),
                navBarScroll = navBarScroll,
                onBack = { activePersonalMixId = null },
            )
        }

        // Full-screen ArtistScreen rendered as a sibling outside appBackdrop (never nests layerBackdrops)
        if (artistOpen) {
            ArtistScreenHost(
                vm = vm,
                settings = settings,
                artistBackdrop = artistBackdrop,
                bottomBarInset = bottomBarInset,
                navBarScroll = navBarScroll,
                hasBlockingOverlay = showNowPlaying ||
                    navState.showSettingsSheet ||
                    navState.showStatsScreen ||
                    navState.showConnectSheet ||
                    showUserMenu ||
                    trackOptionsTarget != null ||
                    heldContextTarget != null ||
                    hasAddToPlaylistTargets ||
                    showDownloadsSheet ||
                    showAudioOutputSheet ||
                    showAudioPipeline ||
                    showEqualizerStudio ||
                    showSleepTimer ||
                    showAudioControls ||
                    collectionOpen,
                onShareTarget = { target -> shareTarget = target },
                onStatusMessage = { msg -> visiblePlaylistStatus = msg },
                onAvatarClick = { showUserMenu = true },
                onTrackOptions = { track, bounds -> trackOptionsTarget = TrackMenuRequest(track, bounds) },
                onTrackLongClick = { track, trackNum, bounds -> openTrackHeldMenu(track, trackNum, bounds) },
                onReleaseLongClick = { release, bounds ->
                    heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                        browseId = release.id,
                        title = release.title,
                        subtitle = release.subtitle,
                        coverUrl = release.thumbnailUrl,
                        isAlbum = release.kindLabel.equals("Album", ignoreCase = true) ||
                            release.kindLabel.equals("Single", ignoreCase = true) ||
                            release.kindLabel.equals(strings.albumLabel, ignoreCase = true) ||
                            release.kindLabel.equals(strings.singleLabel, ignoreCase = true),
                        eyebrow = release.kindLabel.uppercase(),
                        isTopPickTall = false,
                        anchorBounds = bounds,
                    )
                },
            )
        }

        // Top progressive fade scrim behind floating top-bar controls when scrolled
        val topBarCollapsible = !collectionOpen &&
            !moodCategoryOpen &&
            !showAllMoods &&
            !showListeningHistory &&
            navState.activeTab != AndroidTab.Search
        val topCollapsePx = with(androidx.compose.ui.platform.LocalDensity.current) { 72.dp.toPx() }.coerceAtLeast(1f)
        val activeTabListState = when (navState.activeTab) {
            AndroidTab.Home -> homeListState
            AndroidTab.Explore -> exploreListState
            AndroidTab.Radio -> radioListState
            AndroidTab.Library -> libraryListState
            else -> searchListState
        }
        val topBarCollapseProvider: () -> Float = remember(topBarCollapsible, activeTabListState, topCollapsePx) {
            {
                if (topBarCollapsible) {
                    if (activeTabListState.firstVisibleItemIndex > 0) {
                        1f
                    } else {
                        (activeTabListState.firstVisibleItemScrollOffset / topCollapsePx).coerceIn(0f, 1f)
                    }
                } else {
                    0f
                }
            }
        }
        TopFadeBlurOverlay(
            activeListState = when {
                collectionOpen -> collectionListState
                moodCategoryOpen -> moodCategoryListState
                else -> activeTabListState
            },
            alwaysScrolled = showAllMoods || showListeningHistory,
            enabled = !collectionOpen && !artistOpen && !mixDetailOpen,
            pageColor = MaterialTheme.colorScheme.background,
            topHeight = if (topBarCollapsible) statusTopPadding + 10.dp else topBarHeight,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        // Floating sibling top chrome (hidden when ArtistScreen or Mix Detail owns its full-bleed header)
        if (!artistOpen && !mixDetailOpen) {
            FloatingTopChromeHost(
                vm = vm,
                showAllMoods = showAllMoods,
                showListeningHistory = showListeningHistory,
                onCloseListeningHistory = { showListeningHistory = false },
                onCloseAllMoods = { showAllMoods = false },
                onOpenHistory = {
                    showAllMoods = false
                    vm.closeMoodCategory()
                    vm.closeCollection()
                    vm.refreshListeningHistory()
                    showListeningHistory = true
                },
                scrollCollapseProvider = topBarCollapseProvider,
                detailSearchActive = detailSearchActive,
                detailSearchQuery = detailSearchQuery,
                detailSortOrder = detailSortOrder,
                onToggleDetailSearch = {
                    val next = !detailSearchActive
                    detailSearchActive = next
                    if (!next) detailSearchQuery = ""
                },
                onDetailSearchQueryChange = { detailSearchQuery = it },
                onDetailSortOrderChange = { detailSortOrder = it },
                onDetailMoreClick = {
                    val detailState = vm.collectionDetailState.value
                    heldContextTarget = HeldContextTarget.AlbumOrPlaylistCard(
                        browseId = detailState.collectionBrowseId.orEmpty(),
                        title = detailState.collectionTitle.orEmpty(),
                        subtitle = detailState.collectionSubtitle.orEmpty(),
                        coverUrl = detailState.collectionCoverUrl,
                        isAlbum = isCollectionAlbumDetail(
                            detailState.collectionKindLabel,
                            detailState.collectionBrowseId.orEmpty(),
                            strings,
                        ),
                        eyebrow = detailState.collectionKindLabel,
                    )
                },
                onShareCollection = { shareTarget = it },
                onAvatarClick = { showUserMenu = true },
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }

        // Bottom fade scrim behind the floating Liquid Glass navigation bar
        BottomFadeScrim(
            withMiniPlayer = hasActiveTrack,
            pageColor = MaterialTheme.colorScheme.background,
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        // Floating Liquid Glass Tab Bar + MiniPlayer + circular Search pill + Connect Indicator
        CompositionLocalProvider(LocalAppBackdrop provides activeOverlayBackdrop) {
            BottomNavAndConnectHost(
                vm = vm,
                appLanguage = settings.appLanguage,
                navBarScroll = navBarScroll,
                onNavigateTab = { tab ->
                    showAllMoods = false
                    showListeningHistory = false
                    vm.closeMoodCategory()
                    vm.closeArtist()
                    navigateToTab(tab)
                },
                onExpandNowPlaying = { showNowPlaying = true },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = FLOATING_BAR_MAX_WIDTH)
                    .fillMaxWidth(),
            )
        }

        // Liquid Glass 3-dot Track Options Menu (sibling OUTSIDE appBackdrop & ArtistScreen — zero RenderNode cycles)
        if (trackOptionsTarget != null) {
            TrackOptionsHost(
                vm = vm,
                target = trackOptionsTarget,
                backdrop = activeOverlayBackdrop,
                onDismiss = { trackOptionsTarget = null },
                onShare = { shareTarget = it },
                onShowAudioPipeline = { showAudioPipeline = true },
            )
        }

        // Held Long-Press Context Menu (sibling OUTSIDE appBackdrop & ArtistScreen — zero RenderNode cycles)
        CompositionLocalProvider(LocalAppBackdrop provides activeOverlayBackdrop) {
            HeldContextMenuHost(
                vm = vm,
                target = heldContextTarget,
                backdrop = activeOverlayBackdrop,
                onToggleReordering = { isReorderingCollection = !isReorderingCollection },
                onEditPlaylist = { showEditPlaylistDialog = true },
                onDeletePlaylist = { col -> pendingDeletePlaylist = col },
                onDismiss = { heldContextTarget = null },
                onShare = { shareTarget = it },
                onShowAudioPipeline = { showAudioPipeline = true },
                onSetCollectionPickerMeta = { collectionPickerMeta = it },
                onSetPendingAddBrowseId = { pendingAddToPlaylistBrowseId = it },
            )
        }

        // Floating Liquid Glass Account Menu (sibling OUTSIDE appBackdrop & ArtistScreen — zero RenderNode cycles)
        UserMenuHost(
            vm = vm,
            visible = showUserMenu,
            backdrop = activeOverlayBackdrop,
            onDismiss = { showUserMenu = false },
            onOpenDownloads = { showDownloadsSheet = true },
            onOpenHistory = {
                showAllMoods = false
                vm.closeCollection()
                vm.refreshListeningHistory()
                showListeningHistory = true
            },
            onOpenFollowedArtists = {
                showAllMoods = false
                showListeningHistory = false
                vm.closeMoodCategory()
                vm.closeCollection()
                vm.closeArtist()
                vm.refreshFollowedArtists()
                showFollowedArtists = true
            },
        )

        // Floating Platform Sign-In Picker (Deezer, TIDAL, Qobuz, YouTube Music)
        ProviderSignInPickerHost(
            vm = vm,
            visible = navState.showProviderSignInPicker,
            backdrop = activeOverlayBackdrop,
            onDismiss = vm::dismissProviderSignInPicker,
        )

        // Full-screen Followed Artists manager (yields smoothly when opening an artist or album)
        AnimatedVisibility(
            visible = showFollowedArtists && !artistOpen && !collectionOpen,
            enter = slideInVertically(tween(240)) { it / 8 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(200)) { it / 8 } + fadeOut(tween(150)),
            modifier = Modifier.fillMaxSize(),
        ) {
            FollowedArtistsHost(
                vm = vm,
                hasBlockingOverlay = showNowPlaying ||
                    navState.showSettingsSheet ||
                    navState.showStatsScreen ||
                    navState.showConnectSheet ||
                    showUserMenu ||
                    showDownloadsSheet ||
                    showAudioOutputSheet ||
                    showAudioPipeline ||
                    showEqualizerStudio ||
                    showSleepTimer ||
                    showAudioControls,
                onBack = { showFollowedArtists = false },
                onStatusMessage = { msg -> visiblePlaylistStatus = msg },
            )
        }

        if (showWatchSyncDialog) {
            WatchSessionSyncDialog(
                appLanguage = settings.appLanguage,
                hostDeviceId = vm.getLocalConnectDeviceId(),
                hostDeviceName = settings.connectDeviceName,
                prepareConnectHostPort = { vm.prepareWatchSyncHostPort() },
                onPeerPaired = { peerId, peerName, secret ->
                    vm.registerCompanionPeer(
                        peerDeviceId = peerId,
                        peerDeviceName = peerName,
                        sharedSecret = secret,
                        autoConnectNow = false,
                    )
                },
                onDismiss = { showWatchSyncDialog = false },
            )
        }

        // Full-screen monochrome grouped Settings Page
        AnimatedVisibility(
            visible = navState.showSettingsSheet,
            enter = slideInVertically(tween(240)) { it / 8 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(200)) { it / 8 } + fadeOut(tween(150)),
            modifier = Modifier.fillMaxSize(),
        ) {
            SettingsSheetHost(
                vm = vm,
                settings = settings,
                onRequestLocalPermission = requestLocalAudioPermission,
                onAddLocalMusicFolder = { addLocalFolderLauncher.launch(null) },
                onOpenEqualizerStudio = { showEqualizerStudio = true },
                onOpenAudioPipeline = { showAudioPipeline = true },
                onOpenWatchSync = { showWatchSyncDialog = true },
            )
        }

        // Full-screen On-Device Listening Stats
        AnimatedVisibility(
            visible = navState.showStatsScreen,
            enter = slideInVertically(tween(240)) { it / 8 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(200)) { it / 8 } + fadeOut(tween(150)),
            modifier = Modifier.fillMaxSize(),
        ) {
            StatsScreenHost(vm = vm, appLanguage = settings.appLanguage)
        }

        if (navState.showConnectSheet) {
            ConnectSheetHost(vm = vm, appLanguage = settings.appLanguage)
        }

        // Full-screen Self-Hosted Music Servers manager & browser
        AnimatedVisibility(
            visible = navState.showServersSheet && !collectionOpen && !artistOpen,
            enter = slideInVertically(tween(240)) { it / 8 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(200)) { it / 8 } + fadeOut(tween(150)),
            modifier = Modifier.fillMaxSize(),
        ) {
            ServersScreenHost(vm = vm, appLanguage = settings.appLanguage)
        }

        // Fullscreen Pull-Up NowPlayingScreen
        AnimatedVisibility(
            visible = showNowPlaying && hasActiveTrack,
            enter = slideInVertically(
                animationSpec = spring(dampingRatio = 0.86f, stiffness = 360f),
                initialOffsetY = { it },
            ) + fadeIn(tween(200)),
            exit = slideOutVertically(
                animationSpec = spring(dampingRatio = 0.92f, stiffness = 400f),
                targetOffsetY = { it },
            ) + fadeOut(tween(180)),
            modifier = Modifier.fillMaxSize(),
        ) {
            NowPlayingHost(
                vm = vm,
                settings = settings,
                showNowPlaying = showNowPlaying,
                showConnectSheet = navState.showConnectSheet,
                onOpenAudioControls = { showAudioControls = true },
                onOpenSleepTimer = { showSleepTimer = true },
                onOpenAudioPipeline = { showAudioPipeline = true },
                onOpenEqualizerStudio = { showEqualizerStudio = true },
                onOpenAudioOutput = { showAudioOutputSheet = true },
                onShareTrack = { shareTarget = it },
                onStatusMessage = { msg -> visiblePlaylistStatus = msg },
                onDismiss = {
                    vm.setVideoFullscreen(false)
                    showNowPlaying = false
                },
            )
        }

        // Visual Share Card modal (Song / Album / Playlist / Artist)
        SonataShareSheet(
            target = shareTarget,
            backdrop = activeOverlayBackdrop,
            onDismiss = { shareTarget = null },
            onStatusMessage = { msg -> visiblePlaylistStatus = msg },
        )

        // Full-screen Add to Playlist picker (rendered above NowPlaying & ArtistScreen)
        AddToPlaylistHost(
            vm = vm,
            visible = hasAddToPlaylistTargets,
            overrideTitle = collectionPickerMeta?.title,
            overrideSubtitle = collectionPickerMeta?.subtitle,
            overrideCoverUrl = collectionPickerMeta?.coverUrl,
            appLanguage = settings.appLanguage,
            onClearMeta = { collectionPickerMeta = null },
        )

        // Brief floating feedback pill when tracks are added to a playlist
        AnimatedVisibility(
            visible = !visiblePlaylistStatus.isNullOrBlank(),
            enter = slideInVertically(tween(220)) { it / 2 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(180)) { it / 2 } + fadeOut(tween(150)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 112.dp, start = 20.dp, end = 20.dp),
        ) {
            Row(
                modifier = Modifier
                    .clip(CapsulePillShape)
                    .background(themeTokens.eclipseSurface.copy(alpha = 0.96f))
                    .border(
                        0.75.dp,
                        if (visiblePlaylistStatusIsError) {
                            themeTokens.destructive.copy(alpha = 0.55f)
                        } else {
                            themeTokens.cardStroke
                        },
                        CapsulePillShape,
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (visiblePlaylistStatusIsError) SonataIcons.Close else SonataIcons.Check,
                    contentDescription = null,
                    tint = if (visiblePlaylistStatusIsError) themeTokens.destructive else themeTokens.petalLavender,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = visiblePlaylistStatus.orEmpty(),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                    color = themeTokens.onSurfacePrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PendingAddToPlaylistEffect(
    vm: SonataViewModel,
    pendingAddToPlaylistBrowseId: String?,
    onClearPending: () -> Unit,
    onShowPlaylistStatus: (String, Boolean) -> Unit,
) {
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val addToPlaylistStatus by vm.libraryState.collectSliceAsStateWithLifecycle { it.addToPlaylistStatus }
    val addToPlaylistStatusIsError by vm.libraryState.collectSliceAsStateWithLifecycle { it.addToPlaylistStatusIsError }

    LaunchedEffect(detailState.loading, detailState.collectionTracks, pendingAddToPlaylistBrowseId) {
        val pendingId = pendingAddToPlaylistBrowseId
        if (pendingId != null && !detailState.loading) {
            if (detailState.collectionTracks.isNotEmpty()) {
                vm.openAddToPlaylist(detailState.collectionTracks)
                onClearPending()
            } else if (detailState.collectionTitle != null) {
                onClearPending()
            }
        }
    }

    LaunchedEffect(addToPlaylistStatus) {
        val msg = addToPlaylistStatus
        if (!msg.isNullOrBlank()) {
            onShowPlaylistStatus(msg, addToPlaylistStatusIsError)
            vm.clearAddToPlaylistStatus()
        }
    }
}

@Composable
private fun SonataBackHandlerHost(
    vm: SonataViewModel,
    hasOverlayOpen: Boolean,
    collectionOpen: Boolean,
    moodCategoryOpen: Boolean,
    showAllMoods: Boolean,
    showListeningHistory: Boolean,
    activeTab: AndroidTab,
    tabBackStack: MutableList<AndroidTab>,
    onCloseListeningHistory: () -> Unit,
    onCloseAllMoods: () -> Unit,
) {
    val hasSearchQuery by vm.searchState.collectSliceAsStateWithLifecycle { it.query.isNotEmpty() }
    val canStepBackFromSearch = activeTab == AndroidTab.Search && hasSearchQuery
    if (!hasOverlayOpen && (collectionOpen || moodCategoryOpen || showAllMoods || showListeningHistory || canStepBackFromSearch || activeTab != AndroidTab.Home)) {
        BackHandler {
            when {
                collectionOpen -> vm.closeCollection()
                moodCategoryOpen -> vm.closeMoodCategory()
                showListeningHistory -> onCloseListeningHistory()
                showAllMoods -> onCloseAllMoods()
                canStepBackFromSearch -> vm.searchDebounced("")
                tabBackStack.isNotEmpty() -> {
                    val prevTab = tabBackStack.removeAt(tabBackStack.lastIndex)
                    vm.selectTab(prevTab)
                }
                activeTab != AndroidTab.Home -> vm.selectTab(AndroidTab.Home)
            }
        }
    }
}

@Composable
private fun LoginScreenHost(vm: SonataViewModel) {
    val authState by vm.authState.collectAsStateWithLifecycle()
    BackHandler { if (!authState.loginSubmitting) vm.dismissLoginSheet() }
    when (authState.loginSheetProvider) {
        uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC -> {
            YtMusicLoginScreen(
                onCaptured = vm::completeLogin,
                onDismiss = vm::dismissLoginSheet,
                freshSignIn = false,
                submitting = authState.loginSubmitting,
                submissionError = authState.loginError,
            )
        }
        uniffi.sonata_android.AndroidCatalogProvider.TIDAL -> {
            dev.sonata.android.ui.screens.TidalLoginScreen(
                submitting = authState.loginSubmitting,
                errorMessage = authState.loginError,
                onStartPkce = vm::startTidalPkceAuth,
                onCompletePkce = vm::completeTidalPkceAuth,
                onStartDeviceAuth = vm::startTidalDeviceAuth,
                onPollDeviceAuthOnce = vm::pollTidalDeviceAuthOnce,
                onDismiss = vm::dismissLoginSheet,
            )
        }
        uniffi.sonata_android.AndroidCatalogProvider.QOBUZ -> {
            dev.sonata.android.ui.screens.QobuzLoginScreen(
                submitting = authState.loginSubmitting,
                errorMessage = authState.loginError,
                onSubmitCredentials = vm::signInQobuzCredentials,
                onSubmitToken = vm::signInQobuzToken,
                onDismiss = vm::dismissLoginSheet,
            )
        }
        uniffi.sonata_android.AndroidCatalogProvider.DEEZER -> {
            dev.sonata.android.ui.screens.DeezerLoginScreen(
                submitting = authState.loginSubmitting,
                errorMessage = authState.loginError,
                onSubmitArl = vm::signInDeezerArl,
                onDismiss = vm::dismissLoginSheet,
            )
        }
    }
}

@Composable
private fun EditPlaylistDialogHost(
    vm: SonataViewModel,
    onDismiss: () -> Unit,
) {
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val browseId = detailState.collectionBrowseId ?: return
    dev.sonata.android.ui.components.EditPlaylistDialog(
        initialTitle = detailState.collectionTitle.orEmpty(),
        currentCoverUrl = detailState.collectionCoverUrl,
        onDismiss = onDismiss,
        onSave = { newTitle, newDesc, newPrivacy, coverBytes, mimeType, onComplete ->
            vm.editPlaylist(
                playlistId = browseId,
                title = newTitle,
                description = newDesc,
                privacy = newPrivacy,
                coverBytes = coverBytes,
                mimeType = mimeType,
                onComplete = onComplete,
            )
        },
    )
}

@Composable
private fun UpdateAvailableDialogHost(vm: SonataViewModel) {
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    val info = updateState.updateInfo
    if (updateState.showUpdateDialog && info?.updateAvailable == true) {
        UpdateAvailableDialog(
            info = info,
            downloading = updateState.updateDownloading,
            progress = updateState.updateDownloadProgress,
            detail = updateState.updateDownloadDetail,
            error = updateState.updateError,
            hasDownloadedApk = !updateState.downloadedUpdateApkPath.isNullOrBlank(),
            onDownloadOrInstall = vm::downloadAndInstallUpdate,
            onCancelDownload = vm::cancelUpdateDownload,
            onDismiss = vm::dismissUpdateDialog,
        )
    }
}

@Composable
private fun ExtensionVerificationDialogHost(vm: SonataViewModel) {
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, vm) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                vm.onAppForegrounded()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val pending by vm.pendingExtensionVerification.collectAsStateWithLifecycle()
    val active = pending ?: return
    androidx.compose.runtime.key(active.extensionId, active.authUrl) {
        dev.sonata.android.ui.components.ExtensionVerificationDialog(
            extensionId = active.extensionId,
            authUrl = active.authUrl,
            networkRevision = active.networkRevision,
            onGrantCaptured = { vm.completeExtensionVerification(active.extensionId, active.authUrl, it) },
            onDismiss = vm::dismissExtensionVerification,
            onOpenInteractive = vm::openInteractiveExtensionVerification,
            trySilently = active.trySilently,
            userInitiated = active.userInitiated,
        )
    }
}

@Composable
private fun DetailScreenHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    isReorderingCollection: Boolean,
    searchQuery: String = "",
    sortOrder: DetailTrackSortOrder = DetailTrackSortOrder.DEFAULT,
    onExitReordering: () -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    onMoreOptions: (HeldContextTarget.AlbumOrPlaylistCard) -> Unit,
) {
    val strings = LocalSonataStrings.current
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    val detailDownloads by vm.downloads.collectAsStateWithLifecycle()
    val detailSyncedCollections by vm.syncedCollectionIds.collectAsStateWithLifecycle()
    val detailActiveDownloadCollections by vm.activeDownloadCollectionIds.collectAsStateWithLifecycle()
    val detailNormalizedId = remember(detailState.collectionBrowseId, detailState.collectionTitle) {
        val raw = detailState.collectionBrowseId?.takeIf { it.isNotBlank() }
            ?: detailState.collectionTitle?.takeIf { it.isNotBlank() }
            ?: "collection"
        dev.sonata.android.data.SonataDownloadManager.normalizeCollectionOwnershipId(raw)
    }
    val detailIsSynced = remember(detailNormalizedId, detailSyncedCollections) {
        detailNormalizedId in detailSyncedCollections
    }
    val detailTrackIds = remember(detailState.collectionTracks) {
        detailState.collectionTracks.mapTo(HashSet()) { it.id }
    }
    val detailIsDownloading = remember(detailNormalizedId, detailActiveDownloadCollections) {
        detailNormalizedId.isNotEmpty() && detailNormalizedId in detailActiveDownloadCollections
    }
    val detailAllDownloaded = remember(detailIsSynced, detailTrackIds, detailDownloads) {
        if (!detailIsSynced || detailTrackIds.isEmpty()) false
        else {
            val downloadedIds = detailDownloads.mapTo(HashSet()) { it.videoId }
            detailTrackIds.all { it in downloadedIds }
        }
    }
    val detailBrowseId = detailState.collectionBrowseId
    val detailCanSave = !detailBrowseId.isNullOrBlank() &&
        dev.sonata.android.ui.components.isSaveableExternalCollection(
            browseId = detailBrowseId,
            isOwned = vm.isOwnedEditablePlaylist(detailBrowseId),
        )
    val detailIsSaved = remember(
        detailBrowseId,
        libraryState.savedAlbums,
        libraryState.savedExternalPlaylistIds,
        libraryState.playlists,
    ) {
        !detailBrowseId.isNullOrBlank() && vm.isPlaylistSavedToLibrary(detailBrowseId)
    }
    val canSyncDetailCollection = detailState.collectionBrowseId != SonataViewModel.DOWNLOADS_PLAYLIST_ID &&
        detailState.collectionBrowseId?.startsWith("local:album:") != true
    DetailScreen(
        detailState = detailState,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        listState = listState,
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        isDownloading = detailIsDownloading,
        isSynced = detailIsSynced,
        allDownloaded = detailAllDownloaded,
        isSavedInLibrary = detailIsSaved,
        isPlaylistShuffleEnabled = vm.isPlaylistShuffleEnabled(detailState.collectionBrowseId),
        isReordering = isReorderingCollection,
        fullScreenDetailCover = settings.fullScreenDetailCover,
        artworkTintedPages = settings.artworkTintedPages,
        searchQuery = searchQuery,
        sortOrder = sortOrder,
        onPlayTrack = { track ->
            vm.playCollectionTrack(track, detailState.collectionTracks, detailState.collectionBrowseId)
        },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
        onPlayAll = {
            vm.playCollectionAll(detailState.collectionTracks, detailState.collectionBrowseId)
        },
        onTogglePlaylistShuffle = {
            vm.togglePlaylistShuffle(detailState.collectionBrowseId)
        },
        onToggleSaveToLibrary = if (detailCanSave) {
            {
                vm.toggleSaveExternalPlaylist(
                    id = detailBrowseId.orEmpty(),
                    title = detailState.collectionTitle.orEmpty(),
                    subtitle = detailState.collectionSubtitle.orEmpty(),
                    coverUrl = detailState.collectionCoverUrl,
                    kindLabel = detailState.collectionKindLabel.orEmpty(),
                )
            }
        } else {
            null
        },
        onDownloadAll = if (canSyncDetailCollection) {
            {
                vm.toggleCollectionOfflineSync(
                    tracks = detailState.collectionTracks,
                    collectionId = detailNormalizedId,
                )
            }
        } else {
            null
        },
        onMoreOptions = {
            onMoreOptions(
                HeldContextTarget.AlbumOrPlaylistCard(
                    browseId = detailState.collectionBrowseId.orEmpty(),
                    title = detailState.collectionTitle.orEmpty(),
                    subtitle = detailState.collectionSubtitle.orEmpty(),
                    coverUrl = detailState.collectionCoverUrl,
                    isAlbum = isCollectionAlbumDetail(
                        detailState.collectionKindLabel,
                        detailState.collectionBrowseId.orEmpty(),
                        strings,
                    ),
                    eyebrow = detailState.collectionKindLabel,
                ),
            )
        },
        onOpenArtist = { artistName -> vm.openArtist("", artistName) },
        onMoveTrack = detailState.collectionBrowseId?.takeIf { it.isNotBlank() }?.let { bid ->
            { fromIndex, toIndex -> vm.reorderCollectionTrack(bid, fromIndex, toIndex) }
        },
        onRemoveTrack = detailState.collectionBrowseId?.takeIf { vm.canRemoveTrackFromCollection(it) }?.let { bid ->
            { track -> vm.removeTrackFromCollection(bid, track) }
        },
        onExitReordering = onExitReordering,
    )
}

@Composable
private fun MoodCategoryHost(
    vm: SonataViewModel,
    contentPadding: PaddingValues,
    listState: androidx.compose.foundation.lazy.LazyListState,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onCardLongClick: (AndroidHomeCard, String?, Boolean, Rect?) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int?, Rect?) -> Unit,
    onOpenVideoNowPlaying: () -> Unit = {},
) {
    val homeState by vm.homeExploreState.collectAsStateWithLifecycle()
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    MoodCategoryScreen(
        title = homeState.moodCategoryTitle.orEmpty(),
        shelves = homeState.moodCategoryShelves,
        loading = homeState.moodCategoryLoading,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        contentPadding = contentPadding,
        listState = listState,
        modifier = Modifier.nestedScroll(navBarScroll),
        onOpenCard = { card, shelfTracks ->
            vm.openCard(card, shelfTracks)
            if (card.kind == AndroidHomeCardKind.VIDEO) {
                onOpenVideoNowPlaying()
            }
        },
        onCardLongClick = onCardLongClick,
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
    )
}

@Composable
private fun AllMoodsHost(
    vm: SonataViewModel,
    animatedArtwork: Boolean,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onCloseAllMoods: () -> Unit,
) {
    val homeExploreState by vm.homeExploreState.collectAsStateWithLifecycle()
    val artPool = remember(homeExploreState.shelves, homeExploreState.exploreShelves) {
        collectHomeMoodFallbackArt(
            shelves = homeExploreState.shelves,
            exploreShelves = homeExploreState.exploreShelves,
        )
    }
    AllMoodsScreen(
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        moodCategories = homeExploreState.moodCategories,
        artPool = artPool,
        animatedArtwork = animatedArtwork,
        onOpenMood = { title ->
            onCloseAllMoods()
            vm.openMood(title)
        },
        onOpenMoodCategory = { title, browseId, params ->
            onCloseAllMoods()
            vm.openMoodCategory(title, browseId, params)
        },
    )
}

@Composable
private fun ListeningHistoryHost(
    vm: SonataViewModel,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
) {
    val lastPlayedTracks by vm.libraryState.collectSliceAsStateWithLifecycle { it.lastPlayedTracks }
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    ListeningHistoryScreen(
        tracks = lastPlayedTracks,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onShuffleAll = { tracks -> vm.toggleShuffleAndPlay(tracks) },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
    )
}

@Composable
private fun HomeTabHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit,
    onLastPlayedTrackLongClick: (AndroidTrack, Rect?) -> Unit,
    onCardLongClick: (AndroidHomeCard, String?, Boolean, Rect?) -> Unit,
    onPlaylistLongClick: (uniffi.sonata_android.AndroidPlaylist, Rect?) -> Unit,
    onPinnedLongClick: (PinnedCollectionEntry, Rect?) -> Unit,
    onShowAllMoods: () -> Unit,
    onOpenVideoNowPlaying: () -> Unit = {},
) {
    val homeState by vm.homeExploreState.collectAsStateWithLifecycle()
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val authState by vm.authState.collectAsStateWithLifecycle()
    val serversState by vm.serversState.collectAsStateWithLifecycle()
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    HomeTabContent(
        homeState = homeState,
        libraryState = libraryState,
        authState = authState,
        serversState = serversState,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        settings = settings,
        listState = listState,
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        onRefresh = vm::loadHome,
        onSignIn = { vm.openProviderSignInPicker() },
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
        onLastPlayedTrackLongClick = onLastPlayedTrackLongClick,
        onCardLongClick = onCardLongClick,
        onPlaylistLongClick = onPlaylistLongClick,
        onPinnedLongClick = onPinnedLongClick,
        onOpenCard = { card, shelfTracks ->
            vm.openCard(card, shelfTracks)
            if (card.kind == AndroidHomeCardKind.VIDEO) {
                onOpenVideoNowPlaying()
            }
        },
        onOpenPlaylist = vm::openPlaylist,
        onOpenPinnedCollection = vm::openPinnedCollection,
        onOpenMood = vm::openMood,
        onSelectHomeMoodChip = vm::selectHomeMoodChip,
        onOpenMoodCategory = vm::openMoodCategory,
        onShowAllMoods = onShowAllMoods,
        onStartPersonalStation = vm::startPersonalStation,
        onStartDiscoveryStation = vm::startDiscoveryStation,
        onOpenServers = { srvId -> vm.openServersScreen(srvId) },
    )
}

@Composable
private fun ExploreTabHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onCardLongClick: (AndroidHomeCard, Rect?) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    onOpenVideoNowPlaying: () -> Unit = {},
) {
    val homeState by vm.homeExploreState.collectAsStateWithLifecycle()
    val playlists by vm.libraryState.collectSliceAsStateWithLifecycle { it.playlists }
    val likedTrackIds by vm.libraryState.collectSliceAsStateWithLifecycle { it.likedTrackIds }
    val lastPlayedTracks by vm.libraryState.collectSliceAsStateWithLifecycle { it.lastPlayedTracks }
    val personalOnlyMode by vm.serversState.collectSliceAsStateWithLifecycle { it.personalOnlyMode }
    val activeTrack by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack }
    val activeTrackId = activeTrack?.id
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    ExploreTabContent(
        homeState = homeState,
        playlists = playlists,
        likedTrackIds = likedTrackIds,
        personalOnlyMode = personalOnlyMode,
        lastPlayedTracks = lastPlayedTracks,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        listState = listState,
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        appLanguage = settings.appLanguage,
        animatedArtwork = settings.animatedArtwork,
        squareVideoThumbnails = settings.squareVideoThumbnails,
        onRefresh = vm::loadHome,
        onOpenMood = vm::openMood,
        onOpenMoodCategory = vm::openMoodCategory,
        onOpenCard = { card, shelfTracks ->
            vm.openCard(card, shelfTracks)
            if (card.kind == AndroidHomeCardKind.VIDEO) {
                onOpenVideoNowPlaying()
            }
        },
        onCardLongClick = onCardLongClick,
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
        onStartDiscoveryStation = vm::startDiscoveryStation,
        activeTrack = activeTrack,
        onStartQuickRadio = { tr -> vm.startQuickRadio(tr) },
        onStartPersonalStation = vm::startPersonalStation,
    )
}

@Composable
private fun PersonalMixDetailHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    mixId: String,
    backdrop: LayerBackdrop,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onBack: () -> Unit,
) {
    val activeTrack by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack }
    val personalMixesState by vm.personalMixesState.collectAsStateWithLifecycle()
    val mix = remember(personalMixesState.mixes, mixId) {
        personalMixesState.mixes.firstOrNull { it.id == mixId }
    } ?: return
    val mixStrings = remember(settings.appLanguage) {
        dev.sonata.android.ui.i18n.mixUiStrings(settings.appLanguage)
    }
    dev.sonata.android.ui.screens.PersonalMixPlaylistDetailScreen(
        mix = mix,
        activeTrackId = activeTrack?.id,
        appLanguage = settings.appLanguage,
        strings = mixStrings,
        contentPadding = contentPadding,
        fullScreenCoverArt = settings.fullScreenCoverArt && settings.fullScreenDetailCover,
        animatedArtwork = settings.animatedArtwork && !settings.reduceAnimation,
        isRefreshing = personalMixesState.refreshingMixId == mix.id,
        isSaving = personalMixesState.savingMixId == mix.id,
        isSaved = mix.id in personalMixesState.savedMixIds,
        onBack = onBack,
        onEnqueue = { vm.enqueuePersonalMix(mix) },
        onPlayNow = { vm.playPersonalMixNow(mix) },
        onSave = { vm.savePersonalMixToLibrary(mix) },
        onRefreshMix = { vm.refreshPersonalMix(mix.id) },
        onPlayTrack = { track -> vm.playTrack(track, mix.tracks.map { it.track }) },
        onExclude = vm::excludeFromMixes,
        modifier = Modifier.nestedScroll(navBarScroll),
        backdrop = backdrop,
    )
}

@Composable
private fun RadioTabHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    contentPadding: PaddingValues,
    listState: androidx.compose.foundation.lazy.LazyListState,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    selectedMixId: String?,
    onSelectedMixIdChange: (String?) -> Unit,
    onCardLongClick: (AndroidHomeCard, Rect?) -> Unit,
) {
    val homeState by vm.homeExploreState.collectAsStateWithLifecycle()
    val lastPlayedTracks by vm.libraryState.collectSliceAsStateWithLifecycle { it.lastPlayedTracks }
    val activeTrack by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack }
    val personalOnlyMode by vm.serversState.collectSliceAsStateWithLifecycle { it.personalOnlyMode }
    val personalMixesState by vm.personalMixesState.collectAsStateWithLifecycle()
    RadioMixesScreen(
        homeShelves = homeState.shelves,
        radioMixShelves = homeState.radioMixShelves,
        activeTrack = activeTrack,
        contentPadding = contentPadding,
        onStartQuickRadio = { vm.startQuickRadio(activeTrack) },
        onCardClick = { card -> vm.openCard(card, emptyList()) },
        onCardLongClick = onCardLongClick,
        onMoodQueryClick = { title, query -> vm.openMood(title.ifBlank { query }) },
        modifier = Modifier.nestedScroll(navBarScroll),
        listState = listState,
        lastPlayedTracks = lastPlayedTracks,
        refreshing = homeState.refreshing,
        onRefresh = vm::loadHome,
        onStartTrackRadio = { tr -> vm.startQuickRadio(tr) },
        onStartPersonalStation = vm::startPersonalStation,
        onStartDiscoveryStation = vm::startDiscoveryStation,
        personalOnlyMode = personalOnlyMode,
        appLanguage = settings.appLanguage,
        animatedArtwork = settings.animatedArtwork && !settings.reduceAnimation,
        fullScreenCoverArt = settings.fullScreenCoverArt && settings.fullScreenDetailCover,
        selectedMixId = selectedMixId,
        onSelectedMixIdChange = onSelectedMixIdChange,
        personalMixesState = personalMixesState,
        onLoadMixes = vm::loadPersonalMixes,
        onRefreshSingleMix = vm::refreshPersonalMix,
        onEnqueueMix = vm::enqueuePersonalMix,
        onPlayMixNow = vm::playPersonalMixNow,
        onPlayTrackInMix = { track, queue -> vm.playTrack(track, queue) },
        onSaveMixToLibrary = vm::savePersonalMixToLibrary,
        onExcludeFromMixes = vm::excludeFromMixes,
        onRemoveMixExclusion = vm::removeMixExclusion,
        onSetHistoryPaused = vm::setMixHistoryPaused,
        onClearHistory = vm::clearMixHistory,
    )
}

@Composable
private fun LibraryTabHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onPlaylistLongClick: (uniffi.sonata_android.AndroidPlaylist, Rect?) -> Unit,
    onRequestLocalPermission: () -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit,
) {
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val authState by vm.authState.collectAsStateWithLifecycle()
    val serversState by vm.serversState.collectAsStateWithLifecycle()
    val homeShelves by vm.homeExploreState.collectSliceAsStateWithLifecycle { it.shelves }
    val homeTracks by vm.homeExploreState.collectSliceAsStateWithLifecycle { it.tracks }
    val statsSummary by vm.ecosystemState.collectSliceAsStateWithLifecycle { it.statsSummary }
    val connectDeviceLabel by vm.connectState.collectSliceAsStateWithLifecycle { it.activePeer?.deviceName }
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val activeTrackTitle by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.title }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val latestDownloadCoverUrl = remember(downloads) {
        downloads.maxByOrNull { it.downloadedAtMs }?.coverUrl?.takeIf { it.isNotBlank() }
            ?: downloads.firstOrNull { !it.coverUrl.isNullOrBlank() }?.coverUrl
    }
    LibraryTabContent(
        libraryState = libraryState,
        authState = authState,
        serversState = serversState,
        homeShelves = homeShelves,
        homeTracks = homeTracks,
        activeTrackId = activeTrackId,
        activeTrackTitle = activeTrackTitle,
        isPlaying = isPlaying,
        downloadsCount = downloads.size,
        latestDownloadCoverUrl = latestDownloadCoverUrl,
        listState = listState,
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        appLanguage = settings.appLanguage,
        localMusicEnabled = settings.localMusicEnabled,
        onSignIn = { vm.openProviderSignInPicker() },
        onOpenPlaylist = vm::openPlaylist,
        onPlaylistLongClick = onPlaylistLongClick,
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onOpenDownloads = vm::openDownloadsPlaylist,
        onOpenServers = { srvId -> vm.openServersScreen(srvId) },
        onOpenArtist = { id, name -> vm.openArtist(id, name) },
        onRequestLocalPermission = onRequestLocalPermission,
        onRescanLocalMusic = vm::scanLocalMusic,
        onCreatePersonalPlaylist = vm::createPersonalPlaylist,
        onLoadServerSource = { srvId -> vm.loadServerSourceSummary(srvId) },
        onOpenAlbumOrPlaylist = { id, title, cover, sub, kind ->
            vm.openAlbumOrPlaylist(
                id = id,
                title = title,
                coverUrl = cover,
                subtitle = sub,
                kindLabel = kind,
            )
        },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
        statsSummary = statsSummary,
        connectDeviceLabel = connectDeviceLabel,
        onOpenStats = vm::openStatsScreen,
        onOpenConnect = vm::openConnectSheet,
        onOpenDislikedSongs = vm::openDislikedSongsPlaylist,
    )
}

@Composable
private fun SearchTabHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit,
) {
    val searchState by vm.searchState.collectAsStateWithLifecycle()
    val homeState by vm.homeExploreState.collectAsStateWithLifecycle()
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val serversState by vm.serversState.collectAsStateWithLifecycle()
    val activeProvider by vm.authState.collectSliceAsStateWithLifecycle { it.activeProvider }
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    LaunchedEffect(vm) {
        vm.refreshSearchExtensionProviders()
    }
    Column(modifier = Modifier.fillMaxSize()) {
        if (searchState.availableExtensionProviders.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = contentPadding.calculateTopPadding() + 4.dp, bottom = 4.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "search_provider_default") {
                    val selected = searchState.selectedExtensionProviderId == null
                    FilterChip(
                        selected = selected,
                        onClick = { vm.selectSearchExtensionProvider(null) },
                        label = { Text("Sonata") },
                    )
                }
                items(
                    items = searchState.availableExtensionProviders,
                    key = { "search_provider_${it.id}" },
                ) { provider ->
                    val selected = searchState.selectedExtensionProviderId == provider.id
                    FilterChip(
                        selected = selected,
                        onClick = { vm.selectSearchExtensionProvider(provider.id) },
                        label = { Text(provider.displayName) },
                    )
                }
            }
        }
        val adjustedPadding = if (searchState.availableExtensionProviders.isNotEmpty()) {
            PaddingValues(
                start = contentPadding.calculateStartPadding(androidx.compose.ui.platform.LocalLayoutDirection.current),
                top = 4.dp,
                end = contentPadding.calculateEndPadding(androidx.compose.ui.platform.LocalLayoutDirection.current),
                bottom = contentPadding.calculateBottomPadding(),
            )
        } else {
            contentPadding
        }
        SearchTabContent(
            searchState = searchState,
            homeState = homeState,
            libraryState = libraryState,
            serversState = serversState,
            activeProvider = activeProvider,
            activeTrackId = activeTrackId,
            isPlaying = isPlaying,
            listState = listState,
            contentPadding = adjustedPadding,
            modifier = Modifier.weight(1f).nestedScroll(navBarScroll),
            appLanguage = settings.appLanguage,
            onSearchQuery = { q -> vm.searchDebounced(q) },
            onRemoveRecentSearch = vm::removeRecentSearch,
            onClearRecentSearches = vm::clearRecentSearches,
            onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
            onTrackOptions = onTrackOptions,
            onTrackLongClick = onTrackLongClick,
            onOpenPlaylist = vm::openPlaylist,
            onOpenCard = { vm.openCard(it) },
            onOpenAlbumOrPlaylist = { id, title, cover, sub, kind ->
                vm.openAlbumOrPlaylist(
                    id = id,
                    title = title,
                    coverUrl = cover,
                    subtitle = sub,
                    kindLabel = kind,
                )
            },
        )
    }
}

@Composable
private fun ArtistScreenHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    artistBackdrop: LayerBackdrop,
    bottomBarInset: androidx.compose.ui.unit.Dp,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    hasBlockingOverlay: Boolean,
    onShareTarget: (SonataShareTarget) -> Unit,
    onStatusMessage: (String) -> Unit,
    onAvatarClick: () -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    onReleaseLongClick: (ArtistReleaseItem, Rect?) -> Unit,
) {
    val strings = LocalSonataStrings.current
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val authState by vm.authState.collectAsStateWithLifecycle()
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val downloadedIds = remember(downloads) { downloads.map { it.videoId }.toSet() }
    val savedCollectionIds = remember(
        libraryState.savedAlbums,
        libraryState.savedExternalPlaylistIds,
        libraryState.ownedPlaylistIds,
        libraryState.playlists,
    ) {
        buildSet {
            addAll(libraryState.savedExternalPlaylistIds)
            for (alb in libraryState.savedAlbums) {
                val norm = normalizeCollectionId(alb.id)
                if (norm.isNotBlank()) add(norm)
            }
            for (pl in libraryState.playlists) {
                val norm = normalizeCollectionId(pl.id)
                if (norm.isNotBlank() && norm !in libraryState.ownedPlaylistIds) {
                    add(norm)
                }
            }
        }
    }
    val artistData = remember(
        detailState.artistPage,
        libraryState.subscribedArtistIds,
        savedCollectionIds,
        downloadedIds,
        strings,
    ) {
        detailState.artistPage?.toArtistScreenData(
            downloadedIds = downloadedIds,
            strings = strings,
            subscribedArtistIds = libraryState.subscribedArtistIds,
            savedCollectionIds = savedCollectionIds,
        )
    }
    BackHandler(enabled = !hasBlockingOverlay) {
        vm.closeArtist()
    }
    ArtistScreen(
        artist = artistData,
        loading = detailState.artistLoading,
        activeTrackId = activeTrackId,
        userAvatarUrl = if (authState.signedIn) authState.accountProfile?.avatarUrl else null,
        backdrop = artistBackdrop,
        artworkTintedPages = settings.artworkTintedPages,
        contentBottomPadding = PaddingValues(bottom = bottomBarInset),
        onBack = vm::closeArtist,
        onShareArtist = { data ->
            onShareTarget(
                SonataShareTarget.Artist(
                    artistId = data.id,
                    artistName = data.name,
                    subscribers = data.monthlyListeners ?: data.subscriberText,
                    avatarUrl = data.avatarUrl,
                ),
            )
        },
        onAvatarClick = onAvatarClick,
        onPlayTopSongs = { data ->
            val tracks = data.topSongs.map { it.track }
            tracks.firstOrNull()?.let { first -> vm.playTrack(first, tracks) }
        },
        onShuffleTopSongs = { data ->
            val tracks = data.topSongs.map { it.track }
            if (tracks.isNotEmpty()) vm.toggleShuffleAndPlay(tracks)
        },
        onToggleSubscribe = { data ->
            vm.toggleArtistSubscription(
                artistId = data.id,
                channelId = detailState.artistPage?.channelId,
                artistName = data.name,
            )
            onStatusMessage(
                if (data.isSubscribed) strings.unfollowedArtistStatus(data.name) else strings.followedArtistStatus(data.name),
            )
        },
        onOpenRelease = { release ->
            vm.openAlbumOrPlaylist(
                id = release.id,
                title = release.title,
                coverUrl = release.thumbnailUrl,
                subtitle = release.subtitle,
                kindLabel = release.kindLabel,
                year = release.year,
            )
        },
        onSaveRelease = { release ->
            vm.toggleSaveExternalPlaylist(
                id = release.id,
                title = release.title,
                subtitle = release.subtitle,
                coverUrl = release.thumbnailUrl,
                kindLabel = release.kindLabel,
            )
        },
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
        onReleaseLongClick = onReleaseLongClick,
        onOpenAllTopSongs = { data ->
            val tracks = data.topSongs.map { it.track }
            tracks.firstOrNull()?.let { first -> vm.playTrack(first, tracks) }
        },
        onOpenSimilarArtist = { similar -> vm.openArtist(similar.id, similar.name) },
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(navBarScroll),
    )
}

@Composable
private fun TopFadeBlurOverlay(
    activeListState: androidx.compose.foundation.lazy.LazyListState,
    alwaysScrolled: Boolean,
    enabled: Boolean,
    pageColor: Color,
    topHeight: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    val scrolled by remember(activeListState, alwaysScrolled) {
        derivedStateOf {
            alwaysScrolled ||
                activeListState.firstVisibleItemIndex > 0 ||
                activeListState.firstVisibleItemScrollOffset > 28
        }
    }
    val alphaState = animateFloatAsState(
        targetValue = if (enabled && scrolled) 1f else 0f,
        animationSpec = tween(180),
        label = "topFadeAlpha",
    )
    TopFadeBlur(
        pageColor = pageColor,
        topHeight = topHeight,
        modifier = modifier.graphicsLayer { alpha = alphaState.value },
    )
}

@Composable
private fun FloatingTopChromeHost(
    vm: SonataViewModel,
    showAllMoods: Boolean,
    showListeningHistory: Boolean,
    onCloseListeningHistory: () -> Unit,
    onCloseAllMoods: () -> Unit,
    onOpenHistory: () -> Unit,
    scrollCollapseProvider: () -> Float = { 0f },
    detailSearchActive: Boolean = false,
    detailSearchQuery: String = "",
    detailSortOrder: DetailTrackSortOrder = DetailTrackSortOrder.DEFAULT,
    onToggleDetailSearch: () -> Unit = {},
    onDetailSearchQueryChange: (String) -> Unit = {},
    onDetailSortOrderChange: (DetailTrackSortOrder) -> Unit = {},
    onDetailMoreClick: (() -> Unit)? = null,
    onShareCollection: (SonataShareTarget.Collection) -> Unit,
    onAvatarClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalSonataStrings.current
    val navState by vm.navigationState.collectAsStateWithLifecycle()
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val moodCategoryTitle by vm.homeExploreState.collectSliceAsStateWithLifecycle { it.moodCategoryTitle }
    val query by vm.searchState.collectSliceAsStateWithLifecycle { it.query }
    val authState by vm.authState.collectAsStateWithLifecycle()
    FloatingTopChrome(
        navigationState = navState,
        collectionBrowseId = detailState.collectionBrowseId,
        collectionTitle = detailState.collectionTitle,
        moodCategoryTitle = moodCategoryTitle,
        query = query,
        signedIn = authState.signedIn,
        accountProfile = authState.accountProfile,
        showAllMoods = showAllMoods,
        showListeningHistory = showListeningHistory,
        onBack = {
            when {
                detailState.collectionTitle != null -> vm.closeCollection()
                moodCategoryTitle != null -> vm.closeMoodCategory()
                showListeningHistory -> onCloseListeningHistory()
                showAllMoods -> onCloseAllMoods()
            }
        },
        onQueryChange = vm::searchDebounced,
        onSearchSubmit = { vm.search() },
        onShareCollectionClick = {
            val browseId = detailState.collectionBrowseId.orEmpty()
            val colTitle = detailState.collectionTitle.orEmpty()
            if (colTitle.isNotBlank()) {
                onShareCollection(
                    SonataShareTarget.Collection(
                        browseId = browseId,
                        collectionTitle = colTitle,
                        collectionSubtitle = detailState.collectionSubtitle.orEmpty(),
                        coverUrl = detailState.collectionCoverUrl
                            ?: detailState.collectionTracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        isAlbum = detailState.collectionKindLabel.equals("Album", ignoreCase = true) ||
                            detailState.collectionKindLabel.equals("Single", ignoreCase = true) ||
                            detailState.collectionKindLabel.equals(strings.albumLabel, ignoreCase = true) ||
                            detailState.collectionKindLabel.equals(strings.singleLabel, ignoreCase = true) ||
                            browseId.startsWith("MPRE"),
                        trackCount = detailState.collectionTracks.size.takeIf { it > 0 },
                        year = detailState.collectionYear,
                    ),
                )
            }
        },
        onHistoryClick = onOpenHistory,
        onAvatarClick = onAvatarClick,
        modifier = modifier,
        scrollCollapseProvider = scrollCollapseProvider,
        detailSearchActive = detailSearchActive,
        detailSearchQuery = detailSearchQuery,
        detailSortOrder = detailSortOrder,
        onToggleDetailSearch = onToggleDetailSearch,
        onDetailSearchQueryChange = onDetailSearchQueryChange,
        onDetailSortOrderChange = onDetailSortOrderChange,
        onDetailMoreClick = onDetailMoreClick,
    )
}

@Composable
private fun BottomNavAndConnectHost(
    vm: SonataViewModel,
    appLanguage: dev.sonata.android.data.AppLanguage,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onNavigateTab: (AndroidTab) -> Unit,
    onExpandNowPlaying: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val navState by vm.navigationState.collectAsStateWithLifecycle()
    val playbackState by vm.playbackState.collectAsStateWithLifecycle()
    val activeConnectPeer by vm.connectState.collectSliceAsStateWithLifecycle { it.activePeer }
    val eco = remember(appLanguage) { ecosystemStrings(appLanguage) }
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val connectPeer = activeConnectPeer
        if (connectPeer != null) {
            val connectGreen = Color(0xFF34C759)
            Row(
                modifier = Modifier
                    .padding(horizontal = BAR_GUTTER)
                    .padding(bottom = 6.dp)
                    .adaptiveLiquidGlass(
                        shape = CapsulePillShape,
                        surfaceTint = connectGreen.copy(alpha = 0.16f),
                    )
                    .clip(CapsulePillShape)
                    .border(0.75.dp, connectGreen.copy(alpha = 0.55f), CapsulePillShape)
                    .clickable(onClick = vm::openConnectSheet)
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(connectGreen),
                )
                Icon(
                    imageVector = SonataIcons.Wifi,
                    contentDescription = eco.connectDevicesTitle,
                    tint = connectGreen,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = eco.connectPlayingOn(connectPeer.deviceName),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = glassContentColor(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        SonataGlassNavBar(
            selectedTab = navState.activeTab,
            onTabSelected = onNavigateTab,
            scrollConnection = navBarScroll,
            activeTrack = playbackState.activeTrack,
            isPlaying = playbackState.isPlaying,
            isBuffering = playbackState.isBuffering,
            onPlayPause = vm::togglePlayPause,
            onNext = vm::nextTrack,
            onPrevious = vm::prevTrack,
            onExpand = onExpandNowPlaying,
            personalOnlyMode = navState.personalOnlyMode,
        )
    }
}

@Composable
private fun TrackOptionsHost(
    vm: SonataViewModel,
    target: TrackMenuRequest?,
    backdrop: LayerBackdrop,
    onDismiss: () -> Unit,
    onShare: (SonataShareTarget.Track) -> Unit,
    onShowAudioPipeline: () -> Unit,
) {
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val menuDownloads by vm.downloads.collectAsStateWithLifecycle()
    val menuActiveDownloads by vm.activeDownloads.collectAsStateWithLifecycle()
    TrackOptionsMenu(
        track = target?.track,
        isLiked = target?.track?.id?.let { it in libraryState.likedTrackIds } == true,
        isDisliked = target?.track?.id?.let { it in libraryState.dislikedTrackIds } == true,
        isDownloaded = target?.track?.id?.let { id -> menuDownloads.any { it.videoId == id } } == true,
        activeDownload = target?.track?.id?.let { menuActiveDownloads[it] },
        backdrop = backdrop,
        anchorBounds = target?.anchorBounds,
        onDismiss = onDismiss,
        onToggleLike = { t -> vm.toggleStarTrack(t.id, t) },
        onToggleDislike = { t -> vm.toggleDislikeTrack(t) },
        onShareInApp = { t -> onShare(SonataShareTarget.Track(t)) },
        onAddToPlaylist = { t -> vm.openAddToPlaylist(listOf(t)) },
        onRemoveFromPlaylist = detailState.collectionBrowseId
            ?.takeIf { bid ->
                detailState.collectionTitle != null &&
                    vm.canRemoveTrackFromCollection(bid) &&
                    target?.track?.id?.let { tid -> detailState.collectionTracks.any { it.id == tid } } == true
            }
            ?.let { bid ->
                { t -> vm.removeTrackFromCollection(bid, t) }
            },
        onStartRadio = { t -> vm.startQuickRadio(t) },
        onPlayNext = { t -> vm.playNext(t) },
        onAddToQueue = { t -> vm.addToQueue(t) },
        onDownloadTrack = { t -> vm.downloadTrack(t) },
        onRemoveFromCache = { t -> vm.removeTrackFromCache(t.id) },
        onOpenAlbum = { t ->
            vm.openAlbum(
                albumId = t.albumId.orEmpty(),
                albumTitle = t.album.ifBlank { t.title },
                artistName = t.artist,
                coverUrl = t.thumbnailUrl,
            )
        },
        onOpenArtist = { t -> vm.openArtist("", t.artist) },
        onSongInfo = { _ -> onShowAudioPipeline() },
    )
}

@Composable
private fun HeldContextMenuHost(
    vm: SonataViewModel,
    target: HeldContextTarget?,
    backdrop: LayerBackdrop,
    onToggleReordering: () -> Unit,
    onEditPlaylist: () -> Unit,
    onDeletePlaylist: (HeldContextTarget.AlbumOrPlaylistCard) -> Unit,
    onDismiss: () -> Unit,
    onShare: (SonataShareTarget) -> Unit,
    onShowAudioPipeline: () -> Unit,
    onSetCollectionPickerMeta: (HeldContextTarget.AlbumOrPlaylistCard) -> Unit,
    onSetPendingAddBrowseId: (String) -> Unit,
) {
    val strings = LocalSonataStrings.current
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val heldDownloads by vm.downloads.collectAsStateWithLifecycle()
    val heldActiveDownloads by vm.activeDownloads.collectAsStateWithLifecycle()
    val heldSyncedCollections by vm.syncedCollectionIds.collectAsStateWithLifecycle()
    val targetTrack = (target as? HeldContextTarget.TrackRow)?.track
    val targetCollection = target as? HeldContextTarget.AlbumOrPlaylistCard
    val targetColId = targetCollection?.browseId
    val targetNormalizedColId = targetColId?.let(dev.sonata.android.data.SonataDownloadManager::normalizeCollectionOwnershipId)
    val targetIsCollectionSynced = targetNormalizedColId != null && targetNormalizedColId in heldSyncedCollections
    val targetCanDownloadCollection = targetColId != SonataViewModel.DOWNLOADS_PLAYLIST_ID &&
        targetColId?.startsWith("local:album:") != true
    val targetIsPinned = targetColId?.let { vm.isCollectionPinned(it) } == true
    val targetCanSave = targetColId != null &&
        dev.sonata.android.ui.components.isSaveableExternalCollection(
            browseId = targetColId,
            isOwned = vm.isOwnedEditablePlaylist(targetColId),
        )
    val targetIsSaved = targetColId?.let { vm.isPlaylistSavedToLibrary(it) } == true
    val targetIsActiveCollection = targetColId != null && targetColId == detailState.collectionBrowseId
    val targetCanEdit = targetIsActiveCollection && vm.isOwnedEditablePlaylist(targetColId)
    val targetCanDelete = targetColId != null && vm.isDeletablePlaylist(targetColId)
    val targetCanReorder = targetIsActiveCollection && detailState.collectionTracks.size > 1
    val targetCanDeduplicate = targetColId?.startsWith(dev.sonata.android.ui.components.PERSONAL_PLAYLIST_ID_PREFIX) == true
    HeldContextMenu(
        target = target,
        isLiked = targetTrack?.id?.let { it in libraryState.likedTrackIds } == true,
        isDisliked = targetTrack?.id?.let { it in libraryState.dislikedTrackIds } == true,
        isDownloaded = targetTrack?.id?.let { id -> heldDownloads.any { it.videoId == id } } == true,
        activeDownload = targetTrack?.id?.let { heldActiveDownloads[it] },
        isCollectionPinned = targetIsPinned,
        isCollectionSynced = targetIsCollectionSynced,
        canDownloadCollection = targetCanDownloadCollection,
        isCollectionSavedToLibrary = targetIsSaved,
        canSaveCollectionToLibrary = targetCanSave,
        onTogglePinCollection = { col ->
            vm.togglePinCollection(
                id = col.browseId,
                title = col.title,
                subtitle = col.subtitle,
                coverUrl = col.coverUrl,
                kindLabel = col.eyebrow.orEmpty(),
                isAlbum = col.isAlbum,
            )
        },
        onToggleSaveCollectionToLibrary = { col ->
            vm.toggleSaveExternalPlaylist(
                id = col.browseId,
                title = col.title,
                subtitle = col.subtitle,
                coverUrl = col.coverUrl,
                kindLabel = col.eyebrow.orEmpty(),
            )
        },
        onEditCollection = if (targetCanEdit) { { _ -> onEditPlaylist() } } else null,
        onReorderCollectionTracks = if (targetCanReorder) { { _ -> onToggleReordering() } } else null,
        onDeduplicateCollection = targetColId?.takeIf { targetCanDeduplicate }?.let { bid ->
            { vm.deduplicatePersonalPlaylist(bid) }
        },
        onDeleteCollection = if (targetCanDelete) { { col -> onDeletePlaylist(col) } } else null,
        backdrop = backdrop,
        onDismiss = onDismiss,
        onToggleLike = { t -> vm.toggleStarTrack(t.id, t) },
        onToggleDislike = { t -> vm.toggleDislikeTrack(t) },
        onShareTrack = { t -> onShare(SonataShareTarget.Track(t)) },
        onAddTrackToPlaylist = { t -> vm.openAddToPlaylist(listOf(t)) },
        onStartRadio = { t -> vm.startQuickRadio(t) },
        onPlayTrackNext = { t -> vm.playNext(t) },
        onAddTrackToQueue = { t -> vm.addToQueue(t) },
        onDownloadTrack = { t -> vm.downloadTrack(t) },
        onRemoveFromCache = { t -> vm.removeTrackFromCache(t.id) },
        onOpenAlbum = { t ->
            vm.openAlbum(
                albumId = t.albumId.orEmpty(),
                albumTitle = t.album.ifBlank { t.title },
                artistName = t.artist,
                coverUrl = t.thumbnailUrl,
            )
        },
        onOpenArtist = { t -> vm.openArtist("", t.artist) },
        onSongInfo = { _ -> onShowAudioPipeline() },
        onRemoveFromPlaylist = detailState.collectionBrowseId
            ?.takeIf { bid ->
                detailState.collectionTitle != null &&
                    vm.canRemoveTrackFromCollection(bid) &&
                    targetTrack?.id?.let { tid -> detailState.collectionTracks.any { it.id == tid } } == true
            }
            ?.let { bid ->
                { t -> vm.removeTrackFromCollection(bid, t) }
            },
        onRemoveFromLastPlayed = vm::removeFromLastPlayed,
        onPlayCollection = { col ->
            if (col.browseId == detailState.collectionBrowseId && detailState.collectionTracks.isNotEmpty()) {
                vm.playCollectionAll(detailState.collectionTracks, col.browseId)
            } else if (col.browseId == SonataViewModel.DOWNLOADS_PLAYLIST_ID) {
                vm.openDownloadsPlaylist()
            } else {
                vm.openAlbumOrPlaylist(
                    id = col.browseId,
                    title = col.title,
                    coverUrl = col.coverUrl,
                    subtitle = col.subtitle,
                    kindLabel = if (col.isAlbum) strings.albumLabel else strings.playlistLabel,
                )
            }
        },
        onShuffleCollection = { col ->
            if (col.browseId == detailState.collectionBrowseId && detailState.collectionTracks.isNotEmpty()) {
                vm.toggleShuffleAndPlay(detailState.collectionTracks)
            } else {
                vm.playCollectionShuffled(
                    browseId = col.browseId,
                    title = col.title,
                    subtitle = col.subtitle,
                    coverUrl = col.coverUrl,
                )
            }
        },
        onAddCollectionToPlaylist = { col ->
            if (col.browseId == detailState.collectionBrowseId && detailState.collectionTracks.isNotEmpty()) {
                vm.openAddToPlaylist(detailState.collectionTracks)
            } else {
                onSetCollectionPickerMeta(col)
                onSetPendingAddBrowseId(col.browseId)
                vm.openAlbumOrPlaylist(
                    id = col.browseId,
                    title = col.title,
                    coverUrl = col.coverUrl,
                    subtitle = col.subtitle,
                    kindLabel = if (col.isAlbum) strings.albumLabel else strings.playlistLabel,
                )
            }
        },
        onPlayCollectionNext = { col -> vm.enqueueCollectionNext(col.browseId) },
        onAddCollectionToQueue = { col -> vm.enqueueCollectionLater(col.browseId) },
        onDownloadCollection = { col ->
            if (col.browseId == detailState.collectionBrowseId && detailState.collectionTracks.isNotEmpty()) {
                vm.downloadCollection(
                    tracks = detailState.collectionTracks,
                    collectionId = col.browseId.ifBlank { col.title },
                )
            } else {
                vm.downloadCollectionById(col.browseId)
            }
        },
        onOpenCollection = { col ->
            if (col.browseId == SonataViewModel.DOWNLOADS_PLAYLIST_ID) {
                vm.openDownloadsPlaylist()
            } else {
                vm.openAlbumOrPlaylist(
                    id = col.browseId,
                    title = col.title,
                    coverUrl = col.coverUrl,
                    subtitle = col.subtitle,
                    kindLabel = if (col.isAlbum) strings.albumLabel else strings.playlistLabel,
                )
            }
        },
        onShareCollection = { col ->
            onShare(
                SonataShareTarget.Collection(
                    browseId = col.browseId,
                    collectionTitle = col.title,
                    collectionSubtitle = col.subtitle,
                    coverUrl = col.coverUrl,
                    isAlbum = col.isAlbum,
                ),
            )
        },
    )
}

@Composable
private fun UserMenuHost(
    vm: SonataViewModel,
    visible: Boolean,
    backdrop: LayerBackdrop,
    onDismiss: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenFollowedArtists: () -> Unit,
) {
    val authState by vm.authState.collectAsStateWithLifecycle()
    val userMenuDownloads by vm.downloads.collectAsStateWithLifecycle()
    val followedArtistsCount by vm.libraryState.collectSliceAsStateWithLifecycle { it.followedArtists.size }
    UserMenuSheet(
        visible = visible,
        signedIn = authState.signedIn,
        accountProfile = authState.accountProfile,
        downloadedCount = userMenuDownloads.size,
        followedArtistsCount = followedArtistsCount,
        backdrop = backdrop,
        onDismiss = onDismiss,
        onSignIn = { vm.openProviderSignInPicker() },
        onSignOut = vm::signOut,
        onOpenDownloads = onOpenDownloads,
        onOpenHistory = onOpenHistory,
        onOpenFollowedArtists = onOpenFollowedArtists,
        onOpenSettings = vm::openSettingsSheet,
        activeProvider = authState.activeProvider,
        onSignInProvider = { provider -> vm.openLoginSheet(provider) },
        onSignOutProvider = vm::signOutProvider,
    )
}

@Composable
private fun ProviderSignInPickerHost(
    vm: SonataViewModel,
    visible: Boolean,
    backdrop: LayerBackdrop,
    onDismiss: () -> Unit,
) {
    val authState by vm.authState.collectAsStateWithLifecycle()
    dev.sonata.android.ui.components.ProviderSignInPickerSheet(
        visible = visible,
        providerAccounts = authState.providerAccounts,
        backdrop = backdrop,
        onSelectProvider = { provider, alreadySignedIn ->
            if (alreadySignedIn) {
                vm.switchActiveProvider(provider)
            } else {
                vm.openLoginSheet(provider)
            }
        },
        onDismiss = onDismiss,
    )
}

@Composable
private fun FollowedArtistsHost(
    vm: SonataViewModel,
    hasBlockingOverlay: Boolean,
    onBack: () -> Unit,
    onStatusMessage: (String) -> Unit,
) {
    BackHandler(enabled = !hasBlockingOverlay) { onBack() }
    val strings = LocalSonataStrings.current
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val authState by vm.authState.collectAsStateWithLifecycle()
    LaunchedEffect(authState.signedIn, authState.activeProvider) {
        if (authState.signedIn) {
            vm.refreshFollowedArtists()
        }
    }
    FollowedArtistsScreen(
        artists = libraryState.followedArtists,
        subscribedArtistIds = libraryState.subscribedArtistIds,
        signedIn = authState.signedIn,
        activeProvider = authState.activeProvider,
        onBack = onBack,
        onRefresh = vm::refreshFollowedArtists,
        onSignIn = { vm.openProviderSignInPicker() },
        onOpenArtist = { artistId, artistName -> vm.openArtist(artistId, artistName) },
        onToggleFollow = { card ->
            val key = dev.sonata.android.viewmodel.canonicalArtistSubscriptionKey(card.id)
            val wasFollowed = key in libraryState.subscribedArtistIds ||
                libraryState.followedArtists.any { it.id == card.id }
            vm.toggleArtistSubscription(
                artistId = card.id,
                channelId = card.id,
                artistName = card.title,
                thumbnailUrl = card.thumbnailUrl,
                subtitle = card.subtitle,
            )
            onStatusMessage(
                if (wasFollowed) strings.unfollowedArtistStatus(card.title) else strings.followedArtistStatus(card.title),
            )
        },
    )
}

@Composable
private fun SettingsSheetHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    onRequestLocalPermission: () -> Unit,
    onAddLocalMusicFolder: () -> Unit,
    onOpenEqualizerStudio: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
    onOpenWatchSync: () -> Unit,
) {
    BackHandler { vm.dismissSettingsSheet() }
    val authState by vm.authState.collectAsStateWithLifecycle()
    val ecosystemState by vm.ecosystemState.collectAsStateWithLifecycle()
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    val serversState by vm.serversState.collectAsStateWithLifecycle()
    val statusMessage by vm.statusMessage.collectAsStateWithLifecycle()
    val connectState by vm.connectState.collectAsStateWithLifecycle()
    val playbackState by vm.playbackState.collectAsStateWithLifecycle()
    val lyricsState by vm.lyricsState.collectAsStateWithLifecycle()
    val settingsDownloads by vm.downloads.collectAsStateWithLifecycle()
    val settingsDownloadBytes by vm.downloadsTotalBytes.collectAsStateWithLifecycle()
    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
    val storageLabel = if (settings.downloadStorageLocation == dev.sonata.android.data.DownloadStorageLocation.EXTERNAL) {
        strings.storageExternalLabel
    } else {
        strings.storageInternalLabel
    }
    val initialStorageStats = remember(
        settings.downloadStorageLocation,
        settingsDownloads.size,
        settingsDownloadBytes,
        storageLabel,
    ) {
        dev.sonata.android.data.SonataDownloadManager.DownloadStorageStats(
            trackCount = settingsDownloads.size,
            downloadedBytes = settingsDownloadBytes,
            availableBytes = 0L,
            totalBytes = 0L,
            locationLabel = storageLabel,
        )
    }
    val downloadStorageStats by androidx.compose.runtime.produceState(
        initialValue = initialStorageStats,
        key1 = settings.downloadStorageLocation,
        key2 = settingsDownloads.size,
        key3 = settingsDownloadBytes,
    ) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            vm.queryDownloadStorageStats()
        }
    }
    val discordConnected by vm.discordConnected.collectAsStateWithLifecycle()
    val discordStatus by vm.discordStatus.collectAsStateWithLifecycle()
    val activeOutputDevice by vm.activeOutputDevice.collectAsStateWithLifecycle()
    val smartSyncStatus by vm.smartSyncStatus.collectAsStateWithLifecycle()
    val losslessUpgradeStatus by vm.losslessUpgradeStatus.collectAsStateWithLifecycle()
    val toggleLocalMusicFolder = remember(vm) {
        { folder: String ->
            val normalizedTarget = dev.sonata.android.data.LocalMusicScanner.normalizeFolderPath(folder)
            val targetKey = normalizedTarget.lowercase(Locale.ROOT)
            vm.updateSettings { current ->
                val existing = current.localMusicFolders
                val updated = if (existing.any {
                        dev.sonata.android.data.LocalMusicScanner.normalizeFolderPath(it).lowercase(Locale.ROOT) == targetKey
                    }
                ) {
                    existing.filterNot {
                        dev.sonata.android.data.LocalMusicScanner.normalizeFolderPath(it).lowercase(Locale.ROOT) == targetKey
                    }.toSet()
                } else {
                    existing + normalizedTarget
                }
                current.copy(localMusicFolders = updated)
            }
        }
    }
    val appearanceBundle = remember(ecosystemState.supports120Hz) {
        SettingsAppearanceBundle(supports120Hz = ecosystemState.supports120Hz)
    }
    val playbackBundle = remember(
        activeOutputDevice,
        onOpenEqualizerStudio,
        onOpenAudioPipeline,
        ecosystemState.sonataModelsStatus,
        ecosystemState.modelAnalysisCounts,
    ) {
        SettingsPlaybackBundle(
            activeOutputDevice = activeOutputDevice,
            onOpenEqualizerStudio = onOpenEqualizerStudio,
            onOpenAudioPipeline = onOpenAudioPipeline,
            sonataModelsStatus = ecosystemState.sonataModelsStatus,
            modelAnalysisCounts = ecosystemState.modelAnalysisCounts,
        )
    }
    val sourcesBundle = remember(
        authState.signedIn,
        authState.accountProfile,
        authState.activeProvider,
        authState.providerAccounts,
        serversState.servers,
        serversState.serverDiagnostics,
        serversState.localMusicLibrary,
        onRequestLocalPermission,
        onAddLocalMusicFolder,
        toggleLocalMusicFolder,
        vm,
    ) {
        SettingsSourcesBundle(
            signedIn = authState.signedIn,
            accountProfile = authState.accountProfile,
            activeProvider = authState.activeProvider,
            providerAccounts = authState.providerAccounts,
            onSignIn = { vm.openProviderSignInPicker() },
            onSignOut = vm::signOut,
            onSelectProvider = vm::switchActiveProvider,
            onSignInProvider = { provider -> vm.openLoginSheet(provider) },
            onSignOutProvider = vm::signOutProvider,
            servers = serversState.servers,
            serverDiagnostics = serversState.serverDiagnostics,
            onOpenServers = { vm.openServersScreen() },
            onOpenServer = { srvId -> vm.openServersScreen(srvId) },
            onProbeServerHealth = vm::probeServerHealth,
            onRunServerSpeedTest = vm::runServerSpeedTest,
            onRescanServer = vm::rescanServerSource,
            localTrackCount = serversState.localMusicLibrary.tracks.size,
            localPermissionGranted = serversState.localMusicLibrary.permissionGranted,
            localTracks = serversState.localMusicLibrary.tracks,
            localAvailableFolders = serversState.localMusicLibrary.availableFolders,
            onRequestLocalPermission = onRequestLocalPermission,
            onRescanLocalMusic = vm::scanLocalMusic,
            onPlayLocalTrack = vm::playTrack,
            onToggleExcludeNonMusic = { excluded ->
                vm.updateSettings { it.copy(excludeNonMusicAudio = excluded) }
            },
            onToggleLocalMusicFolder = toggleLocalMusicFolder,
            onAddLocalMusicFolder = onAddLocalMusicFolder,
            onClearLocalMusicFolders = {
                vm.updateSettings { it.copy(localMusicFolders = emptySet()) }
            },
            extensionSessionCoordinator = vm.extensionSessionCoordinator,
            onExtensionVerificationRequested = vm::requestExtensionVerification,
        )
    }
    val downloadsBundle = remember(
        downloadStorageStats,
        smartSyncStatus,
        losslessUpgradeStatus,
        vm,
    ) {
        SettingsDownloadsBundle(
            downloadStorageStats = downloadStorageStats,
            smartSyncStatus = smartSyncStatus,
            losslessUpgradeStatus = losslessUpgradeStatus,
            onTriggerSmartSync = { vm.triggerSmartOfflineSync(manual = true) },
            onCancelSmartSync = vm::cancelSmartOfflineSync,
            onUpdateDownloadsToFlac = vm::triggerLosslessDownloadsUpgrade,
            onClearMediaCache = vm::clearMediaCache,
            onClearImageCache = vm::clearImageCache,
            onClearAllDownloads = vm::clearAllDownloads,
        )
    }
    val previewLyrics = remember(lyricsState.trackId, lyricsState.lyrics, playbackState.activeTrack?.id) {
        if (lyricsState.trackId == playbackState.activeTrack?.id) lyricsState.lyrics else emptyList()
    }
    val ecosystemBundle = remember(
        statusMessage,
        updateState.installedVersionName,
        updateState.updateInfo,
        updateState.checkingUpdates,
        discordConnected,
        discordStatus,
        ecosystemState.scrobbleConfig,
        connectState,
        ecosystemState.statsSummary,
        onOpenWatchSync,
        playbackState.activeTrack,
        previewLyrics,
        playbackState.isPlaying,
        vm,
    ) {
        SettingsEcosystemBundle(
            statusMessage = statusMessage,
            installedVersionName = updateState.installedVersionName,
            updateInfo = updateState.updateInfo,
            checkingUpdates = updateState.checkingUpdates,
            onCheckForUpdates = { vm.checkForUpdates(autoPopup = true, isManual = true) },
            onDownloadUpdate = vm::downloadAndInstallUpdate,
            discordConnected = discordConnected,
            discordStatus = discordStatus,
            onSaveDiscordToken = vm::saveDiscordToken,
            onClearDiscordToken = vm::signOutDiscord,
            onReconnectDiscord = vm::reconnectDiscord,
            scrobbleConfig = ecosystemState.scrobbleConfig,
            onSaveScrobbleConfig = vm::saveScrobbleConfig,
            connectState = connectState,
            onOpenConnect = vm::openConnectSheet,
            statsSummary = ecosystemState.statsSummary,
            onOpenStats = vm::openStatsScreen,
            onOpenWatchSync = onOpenWatchSync,
            previewTrack = playbackState.activeTrack,
            previewLyrics = previewLyrics,
            previewIsPlaying = playbackState.isPlaying,
            previewPositionMsProvider = { vm.playbackClock.positionMs },
        )
    }
    LaunchedEffect(vm) {
        vm.refreshSonataModelsStatus()
    }
    SonataSettingsScreen(
        settings = settings,
        onUpdateSettings = vm::updateSettings,
        onBack = vm::dismissSettingsSheet,
        appearance = appearanceBundle,
        playback = playbackBundle,
        sources = sourcesBundle,
        downloads = downloadsBundle,
        ecosystem = ecosystemBundle,
    )
}

@Composable
private fun StatsScreenHost(
    vm: SonataViewModel,
    appLanguage: dev.sonata.android.data.AppLanguage,
) {
    BackHandler { vm.dismissStatsScreen() }
    val ecosystemState by vm.ecosystemState.collectAsStateWithLifecycle()
    StatsScreen(
        window = ecosystemState.statsWindow,
        summary = ecosystemState.statsSummary,
        loading = ecosystemState.statsLoading,
        appLanguage = appLanguage,
        onSelectWindow = vm::selectStatsWindow,
        onRefresh = { vm.refreshListeningStats() },
        onBack = vm::dismissStatsScreen,
    )
}

@Composable
private fun ConnectSheetHost(
    vm: SonataViewModel,
    appLanguage: dev.sonata.android.data.AppLanguage,
) {
    val connectState by vm.connectState.collectAsStateWithLifecycle()
    val hasLocalQueue by vm.playbackState.collectSliceAsStateWithLifecycle { it.queue.isNotEmpty() }
    ConnectSheet(
        connectState = connectState,
        hasLocalQueue = hasLocalQueue,
        appLanguage = appLanguage,
        onToggleEnabled = vm::setConnectEnabled,
        onDeviceNameChange = vm::setConnectDeviceName,
        onRefreshDiscovery = vm::refreshConnectDiscovery,
        onRequestPairApproval = vm::requestPairConnectDevice,
        onCancelPairing = vm::cancelConnectPairing,
        onPairDevice = vm::pairConnectDevice,
        onConnectPaired = vm::connectPairedDevice,
        onDisconnect = vm::disconnectConnectDevice,
        onForgetDevice = vm::forgetConnectDevice,
        onSendCommand = vm::sendConnectCommand,
        onTransferQueue = vm::transferQueueToConnectDevice,
        onDismiss = vm::dismissConnectSheet,
    )
}

@Composable
private fun ServersScreenHost(
    vm: SonataViewModel,
    appLanguage: dev.sonata.android.data.AppLanguage,
) {
    val serversState by vm.serversState.collectAsStateWithLifecycle()
    val serverBrowserState by vm.serverBrowserState.collectAsStateWithLifecycle()
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    ServersScreen(
        servers = serversState.servers,
        browserState = serverBrowserState,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        onBack = vm::dismissServersScreen,
        onOpenServer = vm::openServerBrowser,
        onCloseServerBrowser = vm::closeServerBrowser,
        onSelectLibrary = vm::selectServerLibrary,
        onOpenArtist = vm::openServerArtist,
        onCloseArtist = vm::closeServerArtist,
        onOpenAlbum = vm::openServerAlbum,
        onOpenPlaylist = vm::openPlaylist,
        onOpenWebDavFolder = { path, label -> vm.openWebDavFolder(path, label) },
        onNavigateWebDavBack = vm::navigateWebDavBack,
        onSearchInServer = vm::searchInsideServer,
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onSaveServer = vm::saveServer,
        onDeleteServer = vm::deleteServer,
        onSetServerEnabled = vm::setServerEnabled,
        onTestConnection = vm::testServerConnection,
        onClearTestResult = vm::clearServerTestResult,
        appLanguage = appLanguage,
        serverDiagnostics = serversState.serverDiagnostics,
        onProbeServerHealth = vm::probeServerHealth,
        onRunServerSpeedTest = vm::runServerSpeedTest,
        onRescanServer = vm::rescanServerSource,
    )
}

@Composable
private fun NowPlayingHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    showNowPlaying: Boolean,
    showConnectSheet: Boolean,
    onOpenAudioControls: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
    onOpenEqualizerStudio: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onShareTrack: (SonataShareTarget.Track) -> Unit,
    onStatusMessage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val playbackState by vm.playbackState.collectAsStateWithLifecycle()
    val lyricsState by vm.lyricsState.collectAsStateWithLifecycle()
    val videoState by vm.videoState.collectAsStateWithLifecycle()
    val likedTrackIds by vm.libraryState.collectSliceAsStateWithLifecycle { it.likedTrackIds }
    val connectState by vm.connectState.collectAsStateWithLifecycle()
    val track = playbackState.activeTrack ?: return
    BackHandler(enabled = showNowPlaying && !showConnectSheet) { onDismiss() }
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val activeDownloads by vm.activeDownloads.collectAsStateWithLifecycle()
    val currentCanvas by vm.currentCanvas.collectAsStateWithLifecycle()
    val audioPipelineInfo by vm.audioPipelineInfo.collectAsStateWithLifecycle()
    val mixingState by vm.mixingState.collectAsStateWithLifecycle()
    val sleepTimerRemaining by vm.sleepTimerRemainingMinutes.collectAsStateWithLifecycle()
    val activeLyricsSource by vm.activeLyricsSource.collectAsStateWithLifecycle()
    val isTrackDownloaded = remember(downloads, track.id) {
        downloads.any { it.videoId == track.id }
    }
    val activeTrackDownload = activeDownloads[track.id]
    val lyricOffsetKey = trackLyricOffsetStorageKey(track.id, videoState.videoModeEnabled)
    var trackLyricOffsetMs by remember(lyricOffsetKey, settings.lyricsOffsetMs) {
        mutableLongStateOf(vm.getTrackLyricOffsetMs(lyricOffsetKey))
    }
    NowPlayingScreen(
        track = track,
        playbackState = playbackState,
        lyricsState = lyricsState,
        videoState = videoState,
        isLiked = track.id in likedTrackIds,
        settings = settings,
        currentCanvas = currentCanvas,
        audioPipelineSummary = audioPipelineInfo.codec.ifBlank { null },
        isTrackDownloaded = isTrackDownloaded,
        activeTrackDownload = activeTrackDownload,
        sleepTimerRemaining = sleepTimerRemaining,
        activeLyricsSource = activeLyricsSource,
        trackLyricOffsetMs = trackLyricOffsetMs,
        clock = vm.playbackClock,
        mixingState = mixingState,
        connectDeviceName = connectState.activePeer?.deviceName,
        connectRemoteVolume = connectState.remoteState?.volume,
        onOpenConnectDevices = onOpenAudioOutput,
        onSetConnectVolume = vm::setConnectRemoteVolume,
        onToggleLyrics = vm::toggleLyrics,
        onToggleStar = { vm.toggleStarTrack(track.id, track) },
        onTogglePlayPause = vm::togglePlayPause,
        onNext = vm::nextTrack,
        onPrevious = vm::prevTrack,
        onToggleShuffle = vm::toggleShuffle,
        onToggleRepeat = vm::toggleRepeatMode,
        onSeekTo = vm::seekTo,
        onSeekFraction = vm::seekToFraction,
        onJumpToQueueIndex = vm::jumpToQueueIndex,
        onDownloadTrack = { vm.downloadTrack(track) },
        onRemoveDownload = { vm.removeTrackFromCache(track.id) },
        onOpenAudioControls = onOpenAudioControls,
        onOpenSleepTimer = onOpenSleepTimer,
        onOpenAudioPipeline = onOpenAudioPipeline,
        onOpenEqualizerStudio = onOpenEqualizerStudio,
        onToggleLyricsTranslation = {
            vm.updateSettings { it.copy(lyricsTranslationEnabled = !it.lyricsTranslationEnabled) }
        },
        onToggleLyricsRomanization = {
            vm.updateSettings { it.copy(lyricsRomanizationEnabled = !it.lyricsRomanizationEnabled) }
        },
        onStepLyricOffsetMs = { delta ->
            val next = stepTrackLyricOffsetMs(trackLyricOffsetMs, delta)
            trackLyricOffsetMs = next
            vm.setTrackLyricOffsetMs(lyricOffsetKey, next)
        },
        onResetLyricOffsetMs = {
            trackLyricOffsetMs = 0L
            vm.setTrackLyricOffsetMs(lyricOffsetKey, 0L)
        },
        onToggleAutoplay = vm::toggleAutoplay,
        onShareInApp = { onShareTrack(SonataShareTarget.Track(track)) },
        onStartRadio = { vm.startQuickRadio(track) },
        onPlayNext = { vm.playNext(track) },
        onAddToQueue = { vm.addToQueue(track) },
        onOpenAlbum = {
            onDismiss()
            vm.openAlbum(
                albumId = track.albumId.orEmpty(),
                albumTitle = track.album.ifBlank { track.title },
                artistName = track.artist,
                coverUrl = track.thumbnailUrl,
            )
        },
        onOpenArtist = {
            onDismiss()
            vm.openArtist("", track.artist)
        },
        onOpenSettings = {
            onDismiss()
            vm.openSettingsSheet()
        },
        onAddToPlaylist = { vm.openAddToPlaylist(listOf(track)) },
        onEnableVideoMode = vm::enableVideoMode,
        onDisableVideoMode = vm::disableVideoMode,
        onSelectVideoQuality = vm::selectVideoQuality,
        onSetVideoFullscreen = vm::setVideoFullscreen,
        onSuppressVideoWarning = vm::setSuppressVideoAudioWarning,
        onSelectLyricFont = { fontId -> vm.updateSettings { it.copy(lyricFontId = fontId) } },
        onStatusMessage = onStatusMessage,
        onDismiss = onDismiss,
    )
}

@Composable
private fun AddToPlaylistHost(
    vm: SonataViewModel,
    visible: Boolean,
    overrideTitle: String?,
    overrideSubtitle: String?,
    overrideCoverUrl: String?,
    appLanguage: dev.sonata.android.data.AppLanguage,
    onClearMeta: () -> Unit,
) {
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    AddToPlaylistSheet(
        visible = visible,
        targets = libraryState.addToPlaylistTargets,
        playlists = libraryState.playlists,
        existingPlaylistIds = libraryState.addToPlaylistExistingIds,
        overrideTitle = overrideTitle,
        overrideSubtitle = overrideSubtitle,
        overrideCoverUrl = overrideCoverUrl,
        onDismiss = {
            onClearMeta()
            vm.dismissAddToPlaylist()
        },
        onConfirmAdd = { playlistIds, tracks ->
            onClearMeta()
            vm.addTracksToPlaylists(tracks, playlistIds)
            vm.dismissAddToPlaylist()
        },
        onCreatePlaylist = { title, tracks ->
            onClearMeta()
            vm.createPlaylistWithTracks(title, tracks)
        },
        appLanguage = appLanguage,
    )
}


private fun AndroidArtistPage.toArtistScreenData(
    downloadedIds: Set<String>,
    strings: SonataStrings,
    subscribedArtistIds: Set<String> = emptySet(),
    savedCollectionIds: Set<String> = emptySet(),
): ArtistScreenData {
    val isReleaseSaved: (String) -> Boolean = { releaseId ->
        val norm = normalizeCollectionId(releaseId)
        norm.isNotBlank() && norm in savedCollectionIds
    }
    val latest = latestRelease?.let { card ->
        ArtistReleaseItem(
            id = card.id,
            title = card.title,
            subtitle = card.subtitle,
            kindLabel = if (card.kind == AndroidHomeCardKind.ALBUM) strings.albumLabel else strings.singleLabel,
            thumbnailUrl = card.thumbnailUrl,
            isSaved = isReleaseSaved(card.id),
        )
    }
    val songs = popularTracks.map { t ->
        ArtistTrackItem(
            track = t,
            isExplicit = t.isExplicit,
            isDownloaded = t.id in downloadedIds,
        )
    }
    val albumItems = releases
        .filter { card ->
            card.kind == AndroidHomeCardKind.ALBUM &&
                !card.subtitle.contains("Single", ignoreCase = true) &&
                !card.subtitle.contains("EP", ignoreCase = true)
        }
        .map { card ->
            ArtistReleaseItem(
                id = card.id,
                title = card.title,
                subtitle = card.subtitle,
                kindLabel = strings.albumLabel,
                thumbnailUrl = card.thumbnailUrl,
                isSaved = isReleaseSaved(card.id),
            )
        }
    val singleItems = releases
        .filter { card ->
            card.kind != AndroidHomeCardKind.ALBUM ||
                card.subtitle.contains("Single", ignoreCase = true) ||
                card.subtitle.contains("EP", ignoreCase = true)
        }
        .map { card ->
            ArtistReleaseItem(
                id = card.id,
                title = card.title,
                subtitle = card.subtitle,
                kindLabel = if (card.subtitle.contains("EP", ignoreCase = true)) "EP" else strings.singleLabel,
                thumbnailUrl = card.thumbnailUrl,
                isSaved = isReleaseSaved(card.id),
            )
        }
    val similar = relatedArtists.map { card ->
        ArtistSimilarItem(
            id = card.id,
            name = card.title,
            subtitle = card.subtitle.takeIf { it.isNotBlank() },
            thumbnailUrl = card.thumbnailUrl,
        )
    }
    val subscriptionKey = dev.sonata.android.viewmodel.canonicalArtistSubscriptionKey(id, channelId)
    val subscribed = isSubscribed || subscriptionKey in subscribedArtistIds
    val webdavFallbackSubtitle = if (id.startsWith("webdav:") && subscribers == null && subtitle.isBlank()) {
        listOfNotNull(
            releases.size.takeIf { it > 0 }?.let { strings.servers.serverAlbumsCount(it) },
            popularTracks.size.takeIf { it > 0 }?.let { strings.tracksCount(it) },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
    } else {
        null
    }
    return ArtistScreenData(
        id = id,
        name = name,
        subscriberText = subscribers ?: subtitle.takeIf { it.isNotBlank() } ?: webdavFallbackSubtitle,
        monthlyListeners = monthlyListeners?.takeIf { it.isNotBlank() },
        aboutBio = description?.takeIf { it.isNotBlank() },
        avatarUrl = thumbnailUrl,
        isSubscribed = subscribed,
        latestRelease = latest,
        topSongs = songs,
        albums = albumItems,
        singles = singleItems,
        similarArtists = similar,
    )
}

internal fun isCollectionAlbumDetail(
    kindLabel: String?,
    browseId: String,
    strings: dev.sonata.android.ui.i18n.SonataStrings,
): Boolean = kindLabel.equals("Album", ignoreCase = true) ||
    kindLabel.equals("Single", ignoreCase = true) ||
    kindLabel.equals(strings.albumLabel, ignoreCase = true) ||
    kindLabel.equals(strings.singleLabel, ignoreCase = true) ||
    browseId.startsWith("MPRE") ||
    browseId.startsWith("local:album:")
