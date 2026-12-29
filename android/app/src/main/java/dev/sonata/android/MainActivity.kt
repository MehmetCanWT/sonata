@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.StrictMode
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import dev.sonata.android.data.SonataHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.size.Precision
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.ui.SonataTheme
import dev.sonata.android.ui.theme.LauncherIconManager
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.drawThemeAtmosphericBackdrop
import dev.sonata.android.ui.SystemBarIcons
import dev.sonata.android.data.SonataThumbnailInterceptor
import dev.sonata.android.ui.wear.SonataWearApp
import dev.sonata.android.ui.wear.isWatchDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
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
        val defaultBudget = dev.sonata.android.data.CacheBudgetManager.allocate(
            dev.sonata.android.data.DEFAULT_CACHE_LIMIT_GB,
        )
        SingletonImageLoader.setSafe { appCtx ->
            val budget = runCatching {
                val limitGb = appCtx.getSharedPreferences("sonata_prefs", android.content.Context.MODE_PRIVATE)
                    .getInt("cache_limit_gb", dev.sonata.android.data.DEFAULT_CACHE_LIMIT_GB)
                dev.sonata.android.data.CacheBudgetManager.allocate(limitGb)
            }.getOrDefault(defaultBudget)
            ImageLoader.Builder(appCtx)
                .components {
                    add(
                        OkHttpNetworkFetcherFactory(
                            callFactory = {
                                SonataHttpClient.derived(httpsOnly = false) {
                                    connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                                    readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                                    addInterceptor { chain ->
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
                                }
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
                        .maxSizeBytes(budget.imageCacheBytes)
                        .build()
                }
                .crossfade(false)
                .precision(Precision.INEXACT)
                .allowHardware(true)
                .build()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            dev.sonata.android.data.runCatchingUnit {
                val limitGb = getSharedPreferences("sonata_prefs", android.content.Context.MODE_PRIVATE)
                    .getInt("cache_limit_gb", dev.sonata.android.data.DEFAULT_CACHE_LIMIT_GB)
                val cacheBudget = dev.sonata.android.data.CacheBudgetManager.allocate(limitGb)
                dev.sonata.android.playback.MediaPipelineStore.configureCacheMaxBytes(cacheBudget.exoMediaBytes)
                dev.sonata.android.ui.player.CanvasCache.configureMaxBytes(cacheBudget.canvasVideoBytes)
                dev.sonata.android.ui.player.CanvasCache.configureClipMaxBytes(cacheBudget.canvasClipsBytes, applicationContext)
                dev.sonata.android.data.PageCacheStore.getInstance(applicationContext).configureMaxBytes(cacheBudget.pageCacheBytes)
            }
            dev.sonata.android.data.runCatchingUnit { SingletonImageLoader.get(applicationContext).diskCache }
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


internal class StateFlowSlice<T>(
    val flow: Flow<T>,
    val initial: T,
)

internal fun <S, T> StateFlow<S>.slice(selector: (S) -> T): StateFlowSlice<T> =
    StateFlowSlice(
        flow = map(selector).distinctUntilChanged(),
        initial = selector(value),
    )

@Composable
internal fun <S, T> StateFlow<S>.collectSliceAsStateWithLifecycle(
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
        dev.sonata.android.data.runCatchingUnit {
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
