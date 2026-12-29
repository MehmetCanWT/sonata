/*
 * Material 3 Expressive Now Playing screen:
 * artwork-driven full-bleed solid tonal surface with automatic dark/light ink contrast,
 * peeking horizontal artwork carousel, compact quality tag + floating lyrics pill,
 * minimalist scrubber, centered metadata, frameless high-contrast transport, and
 * clean bottom utility bar (audio controls + queue).
 */
package dev.sonata.android.ui.themes.material3

import android.graphics.Bitmap
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.Player
import androidx.palette.graphics.Palette
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.size.Precision
import coil3.toBitmap
import dev.sonata.android.DetailShareIcon
import dev.sonata.android.LocalAppBackdrop
import dev.sonata.android.LocalGlassDarkSurface
import dev.sonata.android.LocalLiquidGlassEnabled
import dev.sonata.android.LocalNowPlayingExtras
import dev.sonata.android.LocalReduceAnimation
import dev.sonata.android.LocalReduceDynamicBlur
import dev.sonata.android.adaptiveLiquidGlass
import dev.sonata.android.isGlassSupported
import dev.sonata.android.MixingStatusPill
import dev.sonata.android.MixingVisualState
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.PlaybackService
import dev.sonata.android.Shape8
import dev.sonata.android.SonataViewModel
import dev.sonata.android.SonataSessionOwner
import dev.sonata.android.backdrop.backdrops.layerBackdrop
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.CanvasMedia
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.VideoQualityPreference
import dev.sonata.android.data.rememberResolvedLyricFont
import dev.sonata.android.formatDurationMs
import dev.sonata.android.playback.mapMusicToVideoMs
import dev.sonata.android.playback.mapVideoToMusicMs
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.MarqueeText
import dev.sonata.android.ui.PLAYER_ART_PX
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.artworkMemoryCacheKey
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.effectiveArtworkUrl
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.ecosystemStrings
import dev.sonata.android.ui.lyrics.EnhancedLyricsPanel
import dev.sonata.android.ui.lyrics.LyricShareLineItem
import dev.sonata.android.ui.lyrics.LyricShareSelectionOverlay
import dev.sonata.android.ui.lyrics.LyricShareSheet
import dev.sonata.android.ui.lyrics.LyricsProviderHeaderButton
import dev.sonata.android.ui.lyrics.LyricsProviderPickerSheet
import dev.sonata.android.ui.lyrics.buildLyricShareLines
import dev.sonata.android.ui.player.CanvasVideoSurface
import dev.sonata.android.ui.player.InlineMusicVideoStage
import dev.sonata.android.ui.player.NowPlayingOverlays
import dev.sonata.android.ui.player.NowPlayingQueuePanel
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.rememberSmoothLyricClock
import dev.sonata.android.ui.theme.SonataMotion
import dev.sonata.android.viewmodel.LyricsUiState
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.VideoModeUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidTrack
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

// ── Dynamic Artwork Surface Palette ──────────────────────────────────────────

private val M3PlayerDarkInk = Color(0xFF0E0E11)
private val M3PlayerLightInk = Color.White
private val M3PlayerDefaultDarkBg = Color(0xFF221329)

@Immutable
internal data class ExpressiveNowPlayingColors(
    val background: Color,
    val panelBackground: Color,
    val onBackground: Color,
    val onBackgroundMuted: Color,
    val trackInactive: Color,
    val useDarkInk: Boolean,
)

private data class ExpressiveArtworkSeed(
    val dominantArgb: Int,
    val vibrantArgb: Int,
    val avgLightness: Float,
)

private val expressiveSeedCache = LruCache<String, ExpressiveArtworkSeed>(128)
private const val EXPRESSIVE_PALETTE_PX = 128

internal fun argbToHsl(argb: Int): FloatArray {
    val r = ((argb ushr 16) and 0xFF) / 255f
    val g = ((argb ushr 8) and 0xFF) / 255f
    val b = (argb and 0xFF) / 255f
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    val l = (max + min) / 2f
    val s = if (delta == 0f) 0f else delta / (1f - abs(2f * l - 1f))
    val h = when {
        delta == 0f -> 0f
        max == r -> ((g - b) / delta) % 6f
        max == g -> ((b - r) / delta) + 2f
        else -> ((r - g) / delta) + 4f
    } * 60f
    return floatArrayOf(if (h < 0f) h + 360f else h, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
}

internal fun hslToArgb(h: Float, s: Float, l: Float): Int {
    val hue = ((h % 360f) + 360f) % 360f
    val sat = s.coerceIn(0f, 1f)
    val lit = l.coerceIn(0f, 1f)
    val c = (1f - abs(2f * lit - 1f)) * sat
    val x = c * (1f - abs((hue / 60f) % 2f - 1f))
    val m = lit - c / 2f
    val (r1, g1, b1) = when {
        hue < 60f -> Triple(c, x, 0f)
        hue < 120f -> Triple(x, c, 0f)
        hue < 180f -> Triple(0f, c, x)
        hue < 240f -> Triple(0f, x, c)
        hue < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    val r = ((r1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val g = ((g1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val b = ((b1 + m) * 255f).roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

private fun linearizeSrgb(channel: Float): Double =
    if (channel <= 0.03928f) channel / 12.92 else Math.pow((channel + 0.055) / 1.055, 2.4)

internal fun wcagContrastRatio(fgArgb: Int, bgArgb: Int): Double {
    fun luminance(argb: Int): Double {
        val r = linearizeSrgb(((argb ushr 16) and 0xFF) / 255f)
        val g = linearizeSrgb(((argb ushr 8) and 0xFF) / 255f)
        val b = linearizeSrgb((argb and 0xFF) / 255f)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }
    val l1 = luminance(fgArgb)
    val l2 = luminance(bgArgb)
    return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
}

internal fun deriveExpressivePlayerColors(
    dominantArgb: Int,
    vibrantArgb: Int,
    avgLightness: Float,
): ExpressiveNowPlayingColors {
    val domHsl = argbToHsl(dominantArgb)
    val vibHsl = argbToHsl(vibrantArgb)

    val chromaticHue = if (vibHsl[1] >= 0.14f) vibHsl[0] else domHsl[0]
    val isMostlyGrayscale = vibHsl[1] < 0.10f && domHsl[1] < 0.10f

    val panelBg = Color(
        hslToArgb(
            chromaticHue,
            if (isMostlyGrayscale) 0.04f else vibHsl[1].coerceIn(0.20f, 0.56f),
            0.13f,
        ),
    )

    val targetHsl = when {
        // Deep dark artwork -> deep rich plum / midnight / espresso with crisp white ink
        avgLightness < 0.34f || (domHsl[2] < 0.25f && vibHsl[1] < 0.52f) -> floatArrayOf(
            chromaticHue,
            if (isMostlyGrayscale) 0.04f else maxOf(domHsl[1], vibHsl[1] * 0.85f).coerceIn(0.24f, 0.64f),
            avgLightness.coerceIn(0.11f, 0.18f),
        )
        // Bright / pastel artwork -> airy pastel tint (e.g. lavender pink, soft peach) with crisp dark ink
        avgLightness >= 0.56f || domHsl[2] >= 0.62f -> floatArrayOf(
            chromaticHue,
            if (isMostlyGrayscale) 0.05f else maxOf(domHsl[1], vibHsl[1] * 0.72f).coerceIn(0.38f, 0.78f),
            0.89f,
        )
        // Vivid chromatic artwork -> bold vibrant saturated surface (e.g. neon violet) with white ink
        vibHsl[1] >= 0.38f -> floatArrayOf(
            vibHsl[0],
            vibHsl[1].coerceIn(0.58f, 0.88f),
            vibHsl[2].coerceIn(0.42f, 0.54f),
        )
        // Mid-tone muted artwork -> classy deep tinted surface with white ink
        else -> floatArrayOf(
            chromaticHue,
            if (isMostlyGrayscale) 0.04f else domHsl[1].coerceIn(0.22f, 0.48f),
            0.18f,
        )
    }

    var bgArgb = hslToArgb(targetHsl[0], targetHsl[1], targetHsl[2])
    val whiteContrast = wcagContrastRatio(M3PlayerLightInk.toArgb(), bgArgb)
    val darkContrast = wcagContrastRatio(M3PlayerDarkInk.toArgb(), bgArgb)
    val useDarkInk = darkContrast > whiteContrast

    if (useDarkInk && darkContrast < 7.0) {
        targetHsl[2] = targetHsl[2].coerceAtLeast(0.86f)
        bgArgb = hslToArgb(targetHsl[0], targetHsl[1], targetHsl[2])
    } else if (!useDarkInk && whiteContrast < 4.5) {
        var adjustedL = targetHsl[2]
        while (adjustedL > 0.16f && wcagContrastRatio(M3PlayerLightInk.toArgb(), bgArgb) < 4.5) {
            adjustedL -= 0.03f
            targetHsl[2] = adjustedL
            bgArgb = hslToArgb(targetHsl[0], targetHsl[1], targetHsl[2])
        }
    }

    val ink = if (useDarkInk) M3PlayerDarkInk else M3PlayerLightInk
    return ExpressiveNowPlayingColors(
        background = Color(bgArgb),
        panelBackground = panelBg,
        onBackground = ink,
        onBackgroundMuted = ink.copy(alpha = if (useDarkInk) 0.72f else 0.78f),
        trackInactive = ink.copy(alpha = if (useDarkInk) 0.18f else 0.28f),
        useDarkInk = useDarkInk,
    )
}

private fun extractExpressiveSeed(bitmap: Bitmap): ExpressiveArtworkSeed? {
    val swatches = Palette.from(bitmap).maximumColorCount(16).clearFilters().generate().swatches
    if (swatches.isEmpty()) return null
    var totalPop = 0.0
    var weightedLightness = 0.0
    for (sw in swatches) {
        val hsl = argbToHsl(sw.rgb)
        totalPop += sw.population
        weightedLightness += hsl[2] * sw.population
    }
    val avgLightness = if (totalPop > 0.0) (weightedLightness / totalPop).toFloat() else 0.3f

    val dominant = swatches.maxBy { it.population }
    val filtered = swatches.filter { sw ->
        argbToHsl(sw.rgb)[2] in 0.10f..0.90f
    }.ifEmpty { swatches }
    val vibrant = filtered.maxBy { sw ->
        val hsl = argbToHsl(sw.rgb)
        val chromaScore = hsl[1] * hsl[1] + 0.18f * hsl[1]
        chromaScore * sqrt(sw.population.toFloat())
    }
    return ExpressiveArtworkSeed(
        dominantArgb = dominant.rgb,
        vibrantArgb = vibrant.rgb,
        avgLightness = avgLightness,
    )
}

@Composable
private fun rememberExpressiveNowPlayingColors(
    artworkUrl: String?,
    panelOpen: Boolean,
    reduceAnimation: Boolean,
): ExpressiveNowPlayingColors {
    val context = LocalPlatformContext.current
    var seed by remember(artworkUrl) { mutableStateOf(artworkUrl?.let(expressiveSeedCache::get)) }

    LaunchedEffect(artworkUrl) {
        if (artworkUrl.isNullOrBlank() || seed != null) return@LaunchedEffect
        val request = ImageRequest.Builder(context)
            .data(artworkUrl.artworkAt(CARD_ART_PX))
            .size(EXPRESSIVE_PALETTE_PX)
            .precision(Precision.INEXACT)
            .allowHardware(false)
            .crossfade(false)
            .build()
        val result = SingletonImageLoader.get(context).execute(request)
        val bitmap = (result as? SuccessResult)?.image?.toBitmap() ?: return@LaunchedEffect
        val extracted = withContext(Dispatchers.Default) { extractExpressiveSeed(bitmap) } ?: return@LaunchedEffect
        expressiveSeedCache.put(artworkUrl, extracted)
        seed = extracted
    }

    val base = remember(seed) {
        seed?.let {
            deriveExpressivePlayerColors(
                dominantArgb = it.dominantArgb,
                vibrantArgb = it.vibrantArgb,
                avgLightness = it.avgLightness,
            )
        } ?: ExpressiveNowPlayingColors(
            background = M3PlayerDefaultDarkBg,
            panelBackground = M3PlayerDefaultDarkBg,
            onBackground = M3PlayerLightInk,
            onBackgroundMuted = M3PlayerLightInk.copy(alpha = 0.78f),
            trackInactive = M3PlayerLightInk.copy(alpha = 0.28f),
            useDarkInk = false,
        )
    }

    val effectiveTarget = if (panelOpen) {
        ExpressiveNowPlayingColors(
            background = base.panelBackground,
            panelBackground = base.panelBackground,
            onBackground = M3PlayerLightInk,
            onBackgroundMuted = M3PlayerLightInk.copy(alpha = 0.76f),
            trackInactive = M3PlayerLightInk.copy(alpha = 0.26f),
            useDarkInk = false,
        )
    } else {
        base
    }

    if (reduceAnimation) return effectiveTarget

    val spec = SonataMotion.ambientSpec<Color>(reduceAnimation)
    return ExpressiveNowPlayingColors(
        background = animateColorAsState(effectiveTarget.background, spec, label = "m3NpBg").value,
        panelBackground = effectiveTarget.panelBackground,
        onBackground = animateColorAsState(effectiveTarget.onBackground, spec, label = "m3NpInk").value,
        onBackgroundMuted = animateColorAsState(effectiveTarget.onBackgroundMuted, spec, label = "m3NpMuted").value,
        trackInactive = animateColorAsState(effectiveTarget.trackInactive, spec, label = "m3NpTrack").value,
        useDarkInk = effectiveTarget.useDarkInk,
    )
}

// ── Short, Clean Quality Tag Formatter ───────────────────────────────────────

internal fun formatShortPlayerQualityTag(
    streamBadge: String,
    pipelineSummary: String? = null,
): String? {
    val combined = listOf(streamBadge, pipelineSummary.orEmpty())
        .joinToString(" ")
        .trim()
    if (combined.isBlank()) return null
    val lower = combined.lowercase(Locale.ROOT)
    return when {
        lower.contains("hi-res") ||
            lower.contains("24-bit") ||
            lower.contains("32-bit") ||
            lower.contains("192khz") ||
            lower.contains("192 khz") ||
            lower.contains("96khz") ||
            lower.contains("96 khz") ||
            lower.contains("88.2khz") ||
            lower.contains("88.2 khz") -> "HI-RES"
        lower.contains("flac") ||
            lower.contains("alac") ||
            lower.contains("wav") ||
            lower.contains("pcm") ||
            lower.contains("dsd") ||
            lower.contains("lossless") ||
            lower.contains("hi-fi") ||
            lower.contains("hifi") -> "HIFI"
        lower.contains("extreme") -> "EXTREME"
        lower.contains("320") || lower.contains("256") || lower.contains("hq") -> "HQ"
        lower.contains("opus") -> "OPUS"
        lower.contains("aac") -> "AAC"
        lower.contains("mp3") -> "MP3"
        else -> null
    }
}

// ── Material 3 Expressive Now Playing Screen ─────────────────────────────────

@Composable
internal fun Material3ExpressiveNowPlayingScreen(
    track: AndroidTrack,
    playbackState: PlaybackUiState,
    lyricsState: LyricsUiState,
    videoState: VideoModeUiState,
    isLiked: Boolean,
    settings: SonataSettingsState,
    currentCanvas: CanvasMedia?,
    audioPipelineSummary: String?,
    isTrackDownloaded: Boolean,
    activeTrackDownload: ActiveDownload?,
    sleepTimerRemaining: Int?,
    trackLyricOffsetMs: Long,
    clock: PlaybackClockState,
    mixingState: MixingVisualState = MixingVisualState(),
    onOpenAudioOutput: () -> Unit,
    onToggleLyrics: () -> Unit,
    onToggleStar: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onToggleShuffle: () -> Unit,
    onToggleRepeat: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekFraction: (Float) -> Unit,
    onJumpToQueueIndex: (Int) -> Unit,
    onDownloadTrack: () -> Unit,
    onRemoveDownload: () -> Unit,
    onOpenAudioControls: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
    onToggleLyricsTranslation: () -> Unit,
    onToggleLyricsRomanization: () -> Unit,
    onStepLyricOffsetMs: (Long) -> Unit,
    onResetLyricOffsetMs: () -> Unit,
    onShareInApp: () -> Unit,
    onStartRadio: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onOpenAlbum: () -> Unit,
    onOpenArtist: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onEnableVideoMode: () -> Unit,
    onDisableVideoMode: () -> Unit,
    onSelectVideoQuality: (VideoQualityPreference, Int?) -> Unit,
    onSetVideoFullscreen: (Boolean) -> Unit,
    onSuppressVideoWarning: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onSelectLyricFont: ((String) -> Unit)? = null,
    onStatusMessage: ((String) -> Unit)? = null,
) {
    val extras = LocalNowPlayingExtras.current
    val strings = LocalSonataStrings.current
    val context = LocalContext.current
    val viewModelStoreOwner = LocalViewModelStoreOwner.current
    val sharedVm: SonataViewModel? = viewModelStoreOwner?.let { viewModel<SonataSessionOwner>(viewModelStoreOwner = it).model }
    val detailState = sharedVm?.collectionDetailState?.collectAsStateWithLifecycle()?.value

    val resolvedOnSelectLyricFont: (String) -> Unit = onSelectLyricFont ?: { fontId ->
        sharedVm?.updateSettings { it.copy(lyricFontId = fontId) }
    }
    val resolvedOnStatusMessage: (String) -> Unit = onStatusMessage ?: { msg ->
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
    }
    val resolvedOnSelectLyricsProvider: (String) -> Unit = { providerId ->
        if (sharedVm != null) {
            sharedVm.selectLyricsProvider(providerId)
        } else {
            extras.onSelectLyricsProvider(providerId)
        }
    }

    var showQueue by remember { mutableStateOf(false) }
    var showPlayerOptions by remember { mutableStateOf(false) }
    var showLyricFontPicker by remember { mutableStateOf(false) }
    var showLyricsProviderPicker by remember { mutableStateOf(false) }
    var isSelectingLyricsToShare by remember(track.id, lyricsState.showLyrics) { mutableStateOf(false) }
    var lyricShareInitialIndex by remember(track.id, lyricsState.showLyrics) { mutableStateOf<Int?>(null) }
    var selectedShareLines by remember { mutableStateOf<List<LyricShareLineItem>>(emptyList()) }
    var showVideoWarningDialog by remember { mutableStateOf(false) }
    var showVideoQualityDialog by remember { mutableStateOf(false) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var scrubbing by remember { mutableStateOf(false) }
    var lyricsControlsVisible by remember(lyricsState.showLyrics) { mutableStateOf(true) }

    LaunchedEffect(isSelectingLyricsToShare, scrubbing) {
        if (isSelectingLyricsToShare || scrubbing) lyricsControlsVisible = true
    }

    val (lyricFontFamily, lyricTypeface) = rememberResolvedLyricFont(settings.lyricFontId)
    val lyricPreviewLines = remember(lyricsState.lyrics) {
        lyricsState.lyrics.take(3).map { it.text.trim() }.filter { it.isNotEmpty() }
    }

    if (showLyricsProviderPicker) BackHandler { showLyricsProviderPicker = false }
    if (showLyricFontPicker) BackHandler { showLyricFontPicker = false }
    if (selectedShareLines.isNotEmpty()) BackHandler { selectedShareLines = emptyList() }
    if (isSelectingLyricsToShare) BackHandler { isSelectingLyricsToShare = false }
    if (showQueue && !showPlayerOptions) BackHandler { showQueue = false }
    if (lyricsState.showLyrics && !showQueue && !isSelectingLyricsToShare && selectedShareLines.isEmpty() && !showLyricFontPicker && !showLyricsProviderPicker && !showPlayerOptions) {
        BackHandler { onToggleLyrics() }
    }
    if (showPlayerOptions) BackHandler { showPlayerOptions = false }

    val reduceMotion = LocalReduceAnimation.current
    val panelOpen = lyricsState.showLyrics || showQueue
    val effectiveArtwork = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkUrl() }
    val colors = rememberExpressiveNowPlayingColors(
        artworkUrl = effectiveArtwork,
        panelOpen = panelOpen,
        reduceAnimation = settings.reduceAnimation,
    )

    val smoothClockMs = rememberSmoothLyricClock(
        clock = clock,
        isPlaying = playbackState.isPlaying,
        isBuffering = playbackState.isBuffering,
        fpsLimit = settings.fpsLimit,
        trackKey = track.id,
        playbackSpeed = settings.playbackSpeed,
    )
    val effectiveLyricClockMs = remember(smoothClockMs, videoState.videoModeEnabled, videoState.musicVideoCandidate) {
        derivedStateOf {
            if (videoState.videoModeEnabled) {
                mapVideoToMusicMs(smoothClockMs.value, videoState.musicVideoCandidate?.syncSegments.orEmpty())
            } else {
                smoothClockMs.value
            }
        }
    }
    val lyricSeekTo: (Long) -> Unit = { musicPosMs ->
        val mapped = if (videoState.videoModeEnabled) {
            mapMusicToVideoMs(musicPosMs, videoState.musicVideoCandidate?.syncSegments.orEmpty())
        } else {
            musicPosMs
        }
        onSeekTo(mapped)
    }

    // Match system status bar icon contrast with the dynamic artwork background.
    val playerView = LocalView.current
    val keepScreenOn = videoState.videoModeEnabled || lyricsState.showLyrics
    DisposableEffect(settings.hideStatusBarInPlayer, keepScreenOn, colors.useDarkInk, playerView) {
        val window = (playerView.context as? android.app.Activity)?.window
        val insets = window?.let { WindowCompat.getInsetsController(it, playerView) }
        val priorLightStatus = insets?.isAppearanceLightStatusBars
        val priorLightNav = insets?.isAppearanceLightNavigationBars
        insets?.isAppearanceLightStatusBars = colors.useDarkInk
        insets?.isAppearanceLightNavigationBars = colors.useDarkInk
        if (settings.hideStatusBarInPlayer) {
            insets?.hide(WindowInsetsCompat.Type.statusBars())
        }
        if (keepScreenOn) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (priorLightStatus != null) insets.isAppearanceLightStatusBars = priorLightStatus
            if (priorLightNav != null) insets.isAppearanceLightNavigationBars = priorLightNav
            if (settings.hideStatusBarInPlayer) {
                insets?.show(WindowInsetsCompat.Type.statusBars())
            }
            if (keepScreenOn) {
                window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    val statusBarTop = rememberSafeTopInset()
    val nowPlayingBackdrop = rememberLayerBackdrop()
    val playerSurfaceBackdrop = rememberLayerBackdrop()
    val config = LocalConfiguration.current
    val isLandscape = config.screenWidthDp > config.screenHeightDp && config.screenWidthDp >= 560

    val qualityTag = remember(playbackState.streamBadge, audioPipelineSummary) {
        formatShortPlayerQualityTag(playbackState.streamBadge, audioPipelineSummary)
    }

    // Resolve top context header ("Çalma listesi / R Phonk", or Album / Track context).
    val (contextEyebrow, contextTitle) = remember(detailState, track, strings) {
        val matchesCollection = detailState != null &&
            !detailState.collectionTitle.isNullOrBlank() &&
            detailState.collectionTracks.any { it.id == track.id }
        when {
            matchesCollection -> {
                val label = detailState.collectionKindLabel?.takeIf { it.isNotBlank() } ?: strings.playlistLabel
                label to detailState.collectionTitle.orEmpty()
            }
            !track.album.isNullOrBlank() -> strings.albumLabel to track.album.orEmpty()
            else -> strings.playing to track.artist
        }
    }

    val prevTrack = remember(playbackState.queue, playbackState.queueIndex, playbackState.repeatMode) {
        val q = playbackState.queue
        val idx = playbackState.queueIndex
        when {
            q.size <= 1 || idx < 0 -> null
            idx > 0 -> q[idx - 1]
            playbackState.repeatMode == Player.REPEAT_MODE_ALL -> q.last()
            else -> null
        }
    }
    val nextTrack = remember(playbackState.queue, playbackState.queueIndex, playbackState.repeatMode) {
        val q = playbackState.queue
        val idx = playbackState.queueIndex
        when {
            q.size <= 1 || idx < 0 -> null
            idx < q.lastIndex -> q[idx + 1]
            playbackState.repeatMode == Player.REPEAT_MODE_ALL -> q.first()
            else -> null
        }
    }

    val handleToggleLyrics = {
        if (showQueue) showQueue = false
        onToggleLyrics()
    }
    val handleToggleQueue = {
        val open = !showQueue
        showQueue = open
        if (open && lyricsState.showLyrics) onToggleLyrics()
    }
    val toggleLyricShareSelection = {
        if (isSelectingLyricsToShare) {
            isSelectingLyricsToShare = false
        } else {
            lyricShareInitialIndex = null
            isSelectingLyricsToShare = true
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .offset { IntOffset(0, dragOffsetY.roundToInt().coerceAtLeast(0)) }
            .pointerInput(onDismiss, videoState.videoFullscreen, panelOpen) {
                if (videoState.videoFullscreen || panelOpen) return@pointerInput
                detectVerticalDragGestures(
                    onVerticalDrag = { change, amount ->
                        change.consume()
                        dragOffsetY = (dragOffsetY + amount).coerceAtLeast(0f)
                    },
                    onDragEnd = {
                        if (dragOffsetY > 220f) onDismiss()
                        dragOffsetY = 0f
                    },
                    onDragCancel = { dragOffsetY = 0f },
                )
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(nowPlayingBackdrop),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdrop(playerSurfaceBackdrop)
                    .background(colors.background),
            )
            CompositionLocalProvider(
                LocalAppBackdrop provides playerSurfaceBackdrop,
                LocalGlassDarkSurface provides !colors.useDarkInk,
            ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (isLandscape) {
                            Modifier
                                .windowInsetsPadding(WindowInsets.safeDrawing)
                                .padding(horizontal = 24.dp, vertical = 8.dp)
                        } else {
                            Modifier
                                .padding(top = statusBarTop)
                                .navigationBarsPadding()
                        },
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // 1. Top Header Bar (Dismiss ∨ | Context label + name | Audio Output + Overflow ⋮)
                M3ExpressiveTopBar(
                    eyebrow = contextEyebrow,
                    title = contextTitle,
                    colors = colors,
                    showShareLyricsAction = lyricsState.showLyrics && !showQueue && lyricsState.lyrics.isNotEmpty(),
                    isSelectingLyricsToShare = isSelectingLyricsToShare,
                    showVideoToggle = videoState.musicVideoCandidate != null || videoState.videoModeEnabled,
                    videoModeEnabled = videoState.videoModeEnabled,
                    onDismiss = onDismiss,
                    onOpenAudioOutput = onOpenAudioOutput,
                    onToggleShareLyrics = toggleLyricShareSelection,
                    onToggleVideo = {
                        if (videoState.videoModeEnabled) {
                            onDisableVideoMode()
                        } else if (settings.suppressVideoAudioQualityWarning) {
                            onEnableVideoMode()
                        } else {
                            showVideoWarningDialog = true
                        }
                    },
                    onOpenOptions = { showPlayerOptions = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = if (isLandscape) 0.dp else 18.dp, vertical = 4.dp),
                )

                AnimatedVisibility(
                    visible = mixingState.active,
                    enter = fadeIn(SonataMotion.snappySpec(reduceMotion)),
                    exit = fadeOut(SonataMotion.snappySpec(reduceMotion)),
                ) {
                    MixingStatusPill(
                        mixingState = mixingState,
                        modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
                    )
                }

                if (isLandscape) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            contentAlignment = Alignment.Center,
                        ) {
                            M3StageContent(
                                onOpenArtist = onOpenArtist,
                                track = track,
                                prevTrack = prevTrack,
                                nextTrack = nextTrack,
                                playbackState = playbackState,
                                lyricsState = lyricsState,
                                videoState = videoState,
                                showQueue = showQueue,
                                currentCanvas = currentCanvas,
                                qualityTag = qualityTag,
                                settings = settings,
                                effectiveLyricClockMs = effectiveLyricClockMs,
                                clock = clock,
                                lyricFontFamily = lyricFontFamily,
                                isSelectingLyricsToShare = isSelectingLyricsToShare,
                                lyricShareInitialIndex = lyricShareInitialIndex,
                                lyricsControlsVisible = lyricsControlsVisible,
                                isLandscape = true,
                                onLyricsControlsVisibilityChange = { visible ->
                                    if (!isSelectingLyricsToShare && !scrubbing) lyricsControlsVisible = visible
                                },
                                onNext = onNext,
                                onPrevious = onPrevious,
                                onToggleLyrics = handleToggleLyrics,
                                onOpenAudioPipeline = onOpenAudioPipeline,
                                onToggleShuffle = onToggleShuffle,
                                onToggleRepeat = onToggleRepeat,
                                onToggleAutoplay = extras.onToggleAutoplay,
                                onJumpToQueueIndex = onJumpToQueueIndex,
                                onLyricSeekTo = lyricSeekTo,
                                onOpenSourceInfo = { showLyricsProviderPicker = true },
                                onEnterLyricShareSelection = { idx ->
                                    lyricShareInitialIndex = idx
                                    isSelectingLyricsToShare = true
                                },
                                onCancelLyricShareSelection = { isSelectingLyricsToShare = false },
                                onConfirmLyricShareSelection = { chosen ->
                                    isSelectingLyricsToShare = false
                                    selectedShareLines = chosen
                                },
                                onOpenQualityPicker = extras.onOpenVideoQualityPicker,
                                onEnterFullscreen = extras.onEnterVideoFullscreen,
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            verticalArrangement = Arrangement.SpaceEvenly,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            M3ExpressiveControlStack(
                                track = track,
                                playbackState = playbackState,
                                clock = clock,
                                colors = colors,
                                isLiked = isLiked,
                                showQueue = showQueue,
                                panelOpen = panelOpen,
                                isLandscape = true,
                                onScrubbingChanged = { scrubbing = it },
                                onSeekFraction = onSeekFraction,
                                onShareInApp = onShareInApp,
                                onAddToPlaylist = onAddToPlaylist,
                                onToggleStar = onToggleStar,
                                onOpenArtist = onOpenArtist,
                                onToggleRepeat = onToggleRepeat,
                                onPrevious = onPrevious,
                                onTogglePlayPause = onTogglePlayPause,
                                onNext = onNext,
                                onToggleShuffle = onToggleShuffle,
                                onOpenAudioControls = onOpenAudioControls,
                                onToggleQueue = handleToggleQueue,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                } else {
                    // Portrait layout — matches the Deezer screenshots faithfully
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .widthIn(max = 560.dp)
                            .fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        // Stage: Peeking Carousel OR Synced Lyrics OR Queue Panel
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            AnimatedContent(
                                targetState = panelOpen,
                                transitionSpec = {
                                    fadeIn(SonataMotion.standardSpec(reduceMotion)) togetherWith
                                        fadeOut(SonataMotion.snappySpec(reduceMotion))
                                },
                                label = "m3StagePanelSwitch",
                                modifier = Modifier.fillMaxSize(),
                            ) { isPanel ->
                                if (isPanel) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(horizontal = 24.dp, vertical = 4.dp),
                                    ) {
                                        M3PanelCompactTrackHeader(
                                            onOpenArtist = onOpenArtist,
                                            track = track,
                                            isPlaying = playbackState.isPlaying,
                                            lyricsState = lyricsState,
                                            showLyricsProviderButton = lyricsState.showLyrics && !showQueue,
                                            onOpenLyricsProviderPicker = { showLyricsProviderPicker = true },
                                            onClick = {
                                                isSelectingLyricsToShare = false
                                                if (showQueue) showQueue = false
                                                if (lyricsState.showLyrics) onToggleLyrics()
                                            },
                                        )
                                        Spacer(Modifier.height(10.dp))
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth(),
                                        ) {
                                            M3StageContent(
                                                onOpenArtist = onOpenArtist,
                                                track = track,
                                                prevTrack = prevTrack,
                                                nextTrack = nextTrack,
                                                playbackState = playbackState,
                                                lyricsState = lyricsState,
                                                videoState = videoState,
                                                showQueue = showQueue,
                                                currentCanvas = currentCanvas,
                                                qualityTag = qualityTag,
                                                settings = settings,
                                                effectiveLyricClockMs = effectiveLyricClockMs,
                                                clock = clock,
                                                lyricFontFamily = lyricFontFamily,
                                                isSelectingLyricsToShare = isSelectingLyricsToShare,
                                                lyricShareInitialIndex = lyricShareInitialIndex,
                                                lyricsControlsVisible = lyricsControlsVisible,
                                                isLandscape = false,
                                                onLyricsControlsVisibilityChange = { visible ->
                                                    if (!isSelectingLyricsToShare && !scrubbing) {
                                                        lyricsControlsVisible = visible
                                                    }
                                                },
                                                onNext = onNext,
                                                onPrevious = onPrevious,
                                                onToggleLyrics = handleToggleLyrics,
                                                onOpenAudioPipeline = onOpenAudioPipeline,
                                                onToggleShuffle = onToggleShuffle,
                                                onToggleRepeat = onToggleRepeat,
                                                onToggleAutoplay = extras.onToggleAutoplay,
                                                onJumpToQueueIndex = onJumpToQueueIndex,
                                                onLyricSeekTo = lyricSeekTo,
                                                onOpenSourceInfo = { showLyricsProviderPicker = true },
                                                onEnterLyricShareSelection = { idx ->
                                                    lyricShareInitialIndex = idx
                                                    isSelectingLyricsToShare = true
                                                },
                                                onCancelLyricShareSelection = { isSelectingLyricsToShare = false },
                                                onConfirmLyricShareSelection = { chosen ->
                                                    isSelectingLyricsToShare = false
                                                    selectedShareLines = chosen
                                                },
                                                onOpenQualityPicker = extras.onOpenVideoQualityPicker,
                                                onEnterFullscreen = extras.onEnterVideoFullscreen,
                                            )
                                        }
                                    }
                                } else {
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        M3StageContent(
                                            onOpenArtist = onOpenArtist,
                                            track = track,
                                            prevTrack = prevTrack,
                                            nextTrack = nextTrack,
                                            playbackState = playbackState,
                                            lyricsState = lyricsState,
                                            videoState = videoState,
                                            showQueue = false,
                                            currentCanvas = currentCanvas,
                                            qualityTag = qualityTag,
                                            settings = settings,
                                            effectiveLyricClockMs = effectiveLyricClockMs,
                                            clock = clock,
                                            lyricFontFamily = lyricFontFamily,
                                            isSelectingLyricsToShare = isSelectingLyricsToShare,
                                            lyricShareInitialIndex = lyricShareInitialIndex,
                                            lyricsControlsVisible = lyricsControlsVisible,
                                            isLandscape = false,
                                            onLyricsControlsVisibilityChange = {},
                                            onNext = onNext,
                                            onPrevious = onPrevious,
                                            onToggleLyrics = handleToggleLyrics,
                                            onOpenAudioPipeline = onOpenAudioPipeline,
                                            onToggleShuffle = onToggleShuffle,
                                            onToggleRepeat = onToggleRepeat,
                                            onToggleAutoplay = extras.onToggleAutoplay,
                                            onJumpToQueueIndex = onJumpToQueueIndex,
                                            onLyricSeekTo = lyricSeekTo,
                                            onOpenSourceInfo = { showLyricsProviderPicker = true },
                                            onEnterLyricShareSelection = { idx ->
                                                lyricShareInitialIndex = idx
                                                isSelectingLyricsToShare = true
                                            },
                                            onCancelLyricShareSelection = { isSelectingLyricsToShare = false },
                                            onConfirmLyricShareSelection = { chosen ->
                                                isSelectingLyricsToShare = false
                                                selectedShareLines = chosen
                                            },
                                            onOpenQualityPicker = extras.onOpenVideoQualityPicker,
                                            onEnterFullscreen = extras.onEnterVideoFullscreen,
                                        )
                                    }
                                }
                            }
                        }

                        // Lower controls (collapses smoothly during immersive lyrics scroll)
                        AnimatedVisibility(
                            visible = !lyricsState.showLyrics || lyricsControlsVisible || isSelectingLyricsToShare,
                            enter = fadeIn(SonataMotion.standardSpec(reduceMotion)) + expandVertically(SonataMotion.standardSpec(reduceMotion)),
                            exit = fadeOut(SonataMotion.standardSpec(reduceMotion)) + shrinkVertically(SonataMotion.standardSpec(reduceMotion)),
                        ) {
                            M3ExpressiveControlStack(
                                track = track,
                                playbackState = playbackState,
                                clock = clock,
                                colors = colors,
                                isLiked = isLiked,
                                showQueue = showQueue,
                                panelOpen = panelOpen,
                                isLandscape = false,
                                onScrubbingChanged = { scrubbing = it },
                                onSeekFraction = onSeekFraction,
                                onShareInApp = onShareInApp,
                                onAddToPlaylist = onAddToPlaylist,
                                onToggleStar = onToggleStar,
                                onOpenArtist = onOpenArtist,
                                onToggleRepeat = onToggleRepeat,
                                onPrevious = onPrevious,
                                onTogglePlayPause = onTogglePlayPause,
                                onNext = onNext,
                                onToggleShuffle = onToggleShuffle,
                                onOpenAudioControls = onOpenAudioControls,
                                onToggleQueue = handleToggleQueue,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
            }
        }

        // Shared Now Playing overlays (Options sheet, Video dialogs, Lyric Font Picker)
        NowPlayingOverlays(
            track = track,
            playbackState = playbackState,
            videoState = videoState,
            settings = settings,
            clock = clock,
            isLiked = isLiked,
            isTrackDownloaded = isTrackDownloaded,
            activeTrackDownload = activeTrackDownload,
            sleepTimerRemaining = sleepTimerRemaining,
            trackLyricOffsetMs = trackLyricOffsetMs,
            audioPipelineSummary = audioPipelineSummary,
            nowPlayingBackdrop = nowPlayingBackdrop,
            forceDarkGlass = !colors.useDarkInk,
            showPlayerOptions = showPlayerOptions,
            showVideoWarningDialog = showVideoWarningDialog,
            showVideoQualityDialog = showVideoQualityDialog,
            onDismissOptions = { showPlayerOptions = false },
            onToggleStar = onToggleStar,
            onAddToPlaylist = onAddToPlaylist,
            onShareInApp = onShareInApp,
            onOpenAudioControls = onOpenAudioControls,
            onOpenAudioPipeline = onOpenAudioPipeline,
            onDownloadTrack = onDownloadTrack,
            onRemoveDownload = onRemoveDownload,
            onOpenSleepTimer = onOpenSleepTimer,
            onStepLyricOffsetMs = onStepLyricOffsetMs,
            onResetLyricOffsetMs = onResetLyricOffsetMs,
            onToggleLyricsRomanization = onToggleLyricsRomanization,
            onToggleLyricsTranslation = onToggleLyricsTranslation,
            showLyricFontPicker = showLyricFontPicker,
            onOpenLyricsFontPicker = { showLyricFontPicker = true },
            onDismissLyricsFontPicker = { showLyricFontPicker = false },
            onSelectLyricFont = resolvedOnSelectLyricFont,
            lyricPreviewLines = lyricPreviewLines,
            onStartRadio = onStartRadio,
            onPlayNext = onPlayNext,
            onAddToQueue = onAddToQueue,
            onOpenAlbum = onOpenAlbum,
            onOpenArtist = onOpenArtist,
            onTogglePlayPause = onTogglePlayPause,
            onNext = onNext,
            onPrevious = onPrevious,
            onSeekTo = onSeekTo,
            onSeekFraction = onSeekFraction,
            onOpenVideoQualityDialog = { showVideoQualityDialog = true },
            onDismissVideoQualityDialog = { showVideoQualityDialog = false },
            onExitVideoFullscreen = { onSetVideoFullscreen(false) },
            onSuppressVideoWarning = onSuppressVideoWarning,
            onConfirmVideoMode = onEnableVideoMode,
            onDismissVideoWarning = { showVideoWarningDialog = false },
            onSelectVideoQuality = onSelectVideoQuality,
        )

        if (selectedShareLines.isNotEmpty()) {
            LyricShareSheet(
                track = track,
                selectedLines = selectedShareLines,
                fontFamily = lyricFontFamily,
                customTypeface = lyricTypeface,
                onDismiss = { selectedShareLines = emptyList() },
                onStatusMessage = resolvedOnStatusMessage,
            )
        }

        if (showLyricsProviderPicker) {
            LyricsProviderPickerSheet(
                lyricsState = lyricsState,
                onSelectProvider = resolvedOnSelectLyricsProvider,
                onDismiss = { showLyricsProviderPicker = false },
                providerOrder = settings.lyricsProviderOrder,
                onReorderProviders = { nextOrder -> sharedVm?.updateLyricsProviderOrder(nextOrder) },
            )
        }
    }
}

// ── Top Bar ──────────────────────────────────────────────────────────────────

@Composable
private fun M3ExpressiveTopBar(
    eyebrow: String,
    title: String,
    colors: ExpressiveNowPlayingColors,
    showShareLyricsAction: Boolean,
    isSelectingLyricsToShare: Boolean,
    showVideoToggle: Boolean,
    videoModeEnabled: Boolean,
    onDismiss: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onToggleShareLyrics: () -> Unit,
    onToggleVideo: () -> Unit,
    onOpenOptions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalSonataStrings.current
    val extras = LocalNowPlayingExtras.current
    val eco = remember(extras.settings.appLanguage) { ecosystemStrings(extras.settings.appLanguage) }
    Box(modifier = modifier.heightIn(min = 56.dp)) {
        val tonalBg = colors.onBackground.copy(alpha = 0.14f)
        val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
        val tonalColors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = tonalBg,
            contentColor = colors.onBackground,
        )
        if (glassOn) {
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .size(48.dp)
                    .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tonalBg),
            ) {
                Icon(
                    imageVector = M3ChevronDownIcon,
                    contentDescription = strings.close,
                    tint = colors.onBackground,
                    modifier = Modifier.size(22.dp),
                )
            }
        } else {
            FilledTonalIconButton(
                onClick = onDismiss,
                colors = tonalColors,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .size(48.dp),
            ) {
                Icon(
                    imageVector = M3ChevronDownIcon,
                    contentDescription = strings.close,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 108.dp)
                .then(
                    if (showVideoToggle) {
                        Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onToggleVideo,
                        )
                    } else {
                        Modifier
                    },
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = if (videoModeEnabled) strings.videoMode else eyebrow,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Normal,
                    textAlign = TextAlign.Center,
                ),
                color = colors.onBackgroundMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                ),
                color = colors.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier.align(Alignment.CenterEnd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (showShareLyricsAction) {
                val shareTint = if (isSelectingLyricsToShare) colors.onBackground else colors.onBackgroundMuted
                if (glassOn) {
                    IconButton(
                        onClick = onToggleShareLyrics,
                        modifier = Modifier
                            .size(48.dp)
                            .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tonalBg),
                    ) {
                        Icon(
                            imageVector = DetailShareIcon,
                            contentDescription = strings.lyricShare.shareLyricsAction,
                            tint = shareTint,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                } else {
                    FilledTonalIconButton(
                        onClick = onToggleShareLyrics,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = tonalBg,
                            contentColor = shareTint,
                        ),
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = DetailShareIcon,
                            contentDescription = strings.lyricShare.shareLyricsAction,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            } else {
                val outputTint = colors.onBackground.copy(alpha = 0.90f)
                if (glassOn) {
                    IconButton(
                        onClick = onOpenAudioOutput,
                        modifier = Modifier
                            .size(48.dp)
                            .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tonalBg),
                    ) {
                        Icon(
                            imageVector = M3CastIcon,
                            contentDescription = LocalSonataStrings.current.audioOutput.title,
                            tint = outputTint,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                } else {
                    FilledTonalIconButton(
                        onClick = onOpenAudioOutput,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = tonalBg,
                            contentColor = outputTint,
                        ),
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = M3CastIcon,
                            contentDescription = LocalSonataStrings.current.audioOutput.title,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            if (glassOn) {
                IconButton(
                    onClick = onOpenOptions,
                    modifier = Modifier
                        .size(48.dp)
                        .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tonalBg),
                ) {
                    Icon(
                        imageVector = SonataIcons.MoreVert,
                        contentDescription = strings.options,
                        tint = colors.onBackground,
                        modifier = Modifier.size(20.dp),
                    )
                }
            } else {
                FilledTonalIconButton(
                    onClick = onOpenOptions,
                    colors = tonalColors,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = SonataIcons.MoreVert,
                        contentDescription = strings.options,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

// ── Compact Header when Lyrics/Queue Panel is Open ──────────────────────────

@Composable
private fun M3PanelCompactTrackHeader(
    onOpenArtist: () -> Unit,
    track: AndroidTrack,
    isPlaying: Boolean,
    lyricsState: LyricsUiState? = null,
    showLyricsProviderButton: Boolean = false,
    onOpenLyricsProviderPicker: () -> Unit = {},
    onClick: () -> Unit,
) {
    val thumbUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(ROW_ART_PX) }
    val thumbReq = rememberArtworkRequest(thumbUrl, ROW_ART_PX, ROW_ART_PX)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onClick),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(Shape8)
                    .background(Color.White.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center,
            ) {
                if (thumbReq != null) {
                    AsyncImage(
                        model = thumbReq,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = SonataIcons.MusicNote,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.65f),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                MarqueeText(
                    text = track.title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = Color.White,
                    enabled = isPlaying,
                )
                Text(
                    text = track.artist,
                    modifier = Modifier.clickable(enabled = track.artist.isNotBlank(), onClick = onOpenArtist),
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.5.sp),
                    color = Color.White.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (showLyricsProviderButton && lyricsState != null) {
            Spacer(Modifier.width(10.dp))
            LyricsProviderHeaderButton(
                lyricsState = lyricsState,
                onClick = onOpenLyricsProviderPicker,
                compact = false,
            )
        }
    }
}

// ── Stage (Peeking Carousel / Lyrics / Queue / Video) ────────────────────────

@Composable
private fun M3StageContent(
    onOpenArtist: () -> Unit,
    track: AndroidTrack,
    prevTrack: AndroidTrack?,
    nextTrack: AndroidTrack?,
    playbackState: PlaybackUiState,
    lyricsState: LyricsUiState,
    videoState: VideoModeUiState,
    showQueue: Boolean,
    currentCanvas: CanvasMedia?,
    qualityTag: String?,
    settings: SonataSettingsState,
    effectiveLyricClockMs: androidx.compose.runtime.State<Long>,
    clock: PlaybackClockState,
    lyricFontFamily: androidx.compose.ui.text.font.FontFamily,
    isSelectingLyricsToShare: Boolean,
    lyricShareInitialIndex: Int?,
    lyricsControlsVisible: Boolean,
    isLandscape: Boolean,
    onLyricsControlsVisibilityChange: (Boolean) -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onToggleLyrics: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
    onToggleShuffle: () -> Unit,
    onToggleRepeat: () -> Unit,
    onToggleAutoplay: () -> Unit,
    onJumpToQueueIndex: (Int) -> Unit,
    onLyricSeekTo: (Long) -> Unit,
    onOpenSourceInfo: () -> Unit,
    onEnterLyricShareSelection: (Int?) -> Unit,
    onCancelLyricShareSelection: () -> Unit,
    onConfirmLyricShareSelection: (List<LyricShareLineItem>) -> Unit,
    onOpenQualityPicker: () -> Unit,
    onEnterFullscreen: () -> Unit,
) {
    when {
        lyricsState.showLyrics && isSelectingLyricsToShare && lyricsState.lyrics.isNotEmpty() -> {
            val shareLines = remember(lyricsState.lyrics, clock.durationMs) {
                buildLyricShareLines(lyricsState.lyrics, clock.durationMs)
            }
            LyricShareSelectionOverlay(
                lines = shareLines,
                initialSelectedIndex = lyricShareInitialIndex,
                fontFamily = lyricFontFamily,
                onCancel = onCancelLyricShareSelection,
                onShareSelected = onConfirmLyricShareSelection,
                modifier = Modifier.fillMaxSize(),
            )
        }
        lyricsState.showLyrics -> {
            val lyricsExtras = LocalNowPlayingExtras.current
            Column(modifier = Modifier.fillMaxSize()) {
                if (isLandscape) {
                    M3PanelCompactTrackHeader(
                        onOpenArtist = onOpenArtist,
                        track = track,
                        isPlaying = playbackState.isPlaying,
                        lyricsState = lyricsState,
                        showLyricsProviderButton = true,
                        onOpenLyricsProviderPicker = onOpenSourceInfo,
                        onClick = onToggleLyrics,
                    )
                    Spacer(Modifier.height(6.dp))
                }
                EnhancedLyricsPanel(
                    trackId = lyricsExtras.trackId,
                    lyrics = lyricsState.lyrics,
                    lyricsLoading = lyricsState.lyricsLoading,
                    clockMs = effectiveLyricClockMs,
                    clock = clock,
                    lyricsBlurEnabled = lyricsExtras.settings.lyricsBlurEnabled,
                    translationEnabled = lyricsExtras.settings.lyricsTranslationEnabled,
                    translationLang = lyricsExtras.settings.effectiveLyricsTranslationLang(),
                    romanizationEnabled = lyricsExtras.settings.lyricsRomanizationEnabled,
                    offsetMs = lyricsExtras.settings.lyricsOffsetMs + lyricsExtras.trackLyricOffsetMs,
                    sourceLabel = lyricsState.activeProvider?.providerName ?: lyricsExtras.activeLyricsSource,
                    activeProviderKey = lyricsState.activeLyricsProviderId.orEmpty(),
                    onToggleTranslation = lyricsExtras.onToggleLyricsTranslation,
                    onToggleRomanization = lyricsExtras.onToggleLyricsRomanization,
                    onStepOffsetMs = lyricsExtras.onStepLyricOffsetMs,
                    onSeekTo = onLyricSeekTo,
                    fontFamily = lyricFontFamily,
                    onOpenSourceInfo = onOpenSourceInfo,
                    onLongPressLine = { idx -> onEnterLyricShareSelection(idx) },
                    controlsVisible = lyricsControlsVisible,
                    onControlsVisibilityChange = onLyricsControlsVisibilityChange,
                    lyricsAlignedByVerse = lyricsState.lyricsAlignedByVerse,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
            }
        }
        showQueue -> {
            NowPlayingQueuePanel(
                queue = playbackState.queue,
                queueIndex = playbackState.queueIndex,
                isPlaying = playbackState.isPlaying,
                shuffleEnabled = playbackState.shuffleEnabled,
                repeatMode = playbackState.repeatMode,
                autoplayEnabled = settings.autoplayEnabled,
                onToggleShuffle = onToggleShuffle,
                onToggleRepeat = onToggleRepeat,
                onToggleAutoplay = onToggleAutoplay,
                onSelectIndex = onJumpToQueueIndex,
            )
        }
        videoState.videoModeEnabled && !videoState.videoFullscreen -> {
            InlineMusicVideoStage(
                artworkUrl = videoState.musicVideoCandidate?.thumbnailUrl ?: track.effectiveArtworkUrl(),
                qualityLabel = videoState.activeVideoQualityLabel,
                isBuffering = playbackState.isBuffering,
                videoLoading = videoState.videoLoading,
                onOpenQualityPicker = onOpenQualityPicker,
                onEnterFullscreen = onEnterFullscreen,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .aspectRatio(16f / 9f),
            )
        }
        else -> {
            M3PeekingArtworkCarousel(
                track = track,
                prevTrack = prevTrack,
                nextTrack = nextTrack,
                isPlaying = playbackState.isPlaying,
                animatedArtwork = settings.animatedArtwork,
                currentCanvas = currentCanvas,
                videoLoading = videoState.videoLoading,
                qualityTag = qualityTag,
                isLandscape = isLandscape,
                onNext = onNext,
                onPrevious = onPrevious,
                onToggleLyrics = onToggleLyrics,
                onOpenAudioPipeline = onOpenAudioPipeline,
            )
        }
    }
}

// ── Peeking Album Artwork Carousel ───────────────────────────────────────────

@Composable
private fun M3PeekingArtworkCarousel(
    track: AndroidTrack,
    prevTrack: AndroidTrack?,
    nextTrack: AndroidTrack?,
    isPlaying: Boolean,
    animatedArtwork: Boolean,
    currentCanvas: CanvasMedia?,
    videoLoading: Boolean,
    qualityTag: String?,
    isLandscape: Boolean,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onToggleLyrics: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
) {
    val strings = LocalSonataStrings.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val dragOffsetX = remember(track.id) { Animatable(0f) }

    val heroUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(PLAYER_ART_PX) }
    val heroPlaceholderKey = remember(track.id, track.thumbnailUrl) {
        artworkMemoryCacheKey(track.effectiveArtworkAt(CARD_ART_PX), 360, 360)
    }
    val heroReq = rememberArtworkRequest(heroUrl, 1024, 1024, placeholderKey = heroPlaceholderKey)
    val prevReq = rememberArtworkRequest(prevTrack?.effectiveArtworkAt(CARD_ART_PX), 512, 512)
    val nextReq = rememberArtworkRequest(nextTrack?.effectiveArtworkAt(CARD_ART_PX), 512, 512)

    val cardShape = RoundedCornerShape(16.dp)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(track.id, prevTrack?.id, nextTrack?.id) {
                detectHorizontalDragGestures(
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        val rawNext = dragOffsetX.value + dragAmount
                        val maxPull = size.width * 0.48f
                        val clamped = when {
                            rawNext > 0f && prevTrack == null -> rawNext.coerceAtMost(size.width * 0.14f)
                            rawNext < 0f && nextTrack == null -> rawNext.coerceAtLeast(-size.width * 0.14f)
                            else -> rawNext.coerceIn(-maxPull, maxPull)
                        }
                        scope.launch { dragOffsetX.snapTo(clamped) }
                    },
                    onDragEnd = {
                        val threshold = with(density) { 78.dp.toPx() }
                        val dx = dragOffsetX.value
                        scope.launch {
                            when {
                                dx < -threshold && nextTrack != null -> {
                                    onNext()
                                    dragOffsetX.snapTo(0f)
                                }
                                dx > threshold && prevTrack != null -> {
                                    onPrevious()
                                    dragOffsetX.snapTo(0f)
                                }
                                else -> dragOffsetX.animateTo(
                                    0f,
                                    spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = Spring.DampingRatioNoBouncy),
                                )
                            }
                        }
                    },
                    onDragCancel = {
                        scope.launch {
                            dragOffsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        val cardSize = if (isLandscape) {
            minOf(maxWidth * 0.86f, maxHeight * 0.90f).coerceIn(190.dp, 320.dp)
        } else {
            minOf(maxWidth * 0.85f, maxHeight * 0.92f).coerceIn(240.dp, 396.dp)
        }
        val gap = 14.dp
        val stepPx = with(density) { (cardSize + gap).toPx() }
        val offsetPx = dragOffsetX.value

        // Left peeking previous track artwork
        if (!isLandscape && prevTrack != null) {
            Box(
                modifier = Modifier
                    .size(cardSize)
                    .graphicsLayer {
                        translationX = -stepPx + offsetPx
                        scaleX = 0.95f
                        scaleY = 0.95f
                        alpha = 0.92f
                    }
                    .clip(cardShape)
                    .background(Color.Black.copy(alpha = 0.18f))
                    .clickable(onClick = onPrevious),
                contentAlignment = Alignment.Center,
            ) {
                if (prevReq != null) {
                    AsyncImage(
                        model = prevReq,
                        contentDescription = prevTrack.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        // Right peeking next track artwork
        if (!isLandscape && nextTrack != null) {
            Box(
                modifier = Modifier
                    .size(cardSize)
                    .graphicsLayer {
                        translationX = stepPx + offsetPx
                        scaleX = 0.95f
                        scaleY = 0.95f
                        alpha = 0.92f
                    }
                    .clip(cardShape)
                    .background(Color.Black.copy(alpha = 0.18f))
                    .clickable(onClick = onNext),
                contentAlignment = Alignment.Center,
            ) {
                if (nextReq != null) {
                    AsyncImage(
                        model = nextReq,
                        contentDescription = nextTrack.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        // Center active album artwork
        Box(
            modifier = Modifier
                .size(cardSize)
                .graphicsLayer {
                    translationX = offsetPx
                }
                .shadow(
                    elevation = 18.dp,
                    shape = cardShape,
                    ambientColor = Color.Black.copy(alpha = 0.34f),
                    spotColor = Color.Black.copy(alpha = 0.38f),
                )
                .clip(cardShape)
                .background(Color.Black.copy(alpha = 0.22f)),
            contentAlignment = Alignment.Center,
        ) {
            if (heroReq != null) {
                AsyncImage(
                    model = heroReq,
                    contentDescription = track.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.50f),
                    modifier = Modifier.size(72.dp),
                )
            }

            if (animatedArtwork && currentCanvas != null && !videoLoading) {
                CanvasVideoSurface(
                    media = currentCanvas,
                    isVisible = isPlaying,
                    preferPortrait = false,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Bottom-left quality tag + bottom-right floating Lyrics pill on one baseline
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!qualityTag.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clickable(onClick = onOpenAudioPipeline),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(Color.Black.copy(alpha = 0.68f))
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = qualityTag,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                ),
                                color = Color.White,
                                maxLines = 1,
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.width(1.dp))
                }

                Surface(
                    onClick = onToggleLyrics,
                    shape = RoundedCornerShape(10.dp),
                    color = Color.White.copy(alpha = 0.96f),
                    shadowElevation = 4.dp,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = M3MicLyricsIcon,
                            contentDescription = null,
                            tint = M3PlayerDarkInk,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = strings.lyrics,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = M3PlayerDarkInk,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

// ── Lower Control Stack ──────────────────────────────────────────────────────

@Composable
private fun M3ExpressiveControlStack(
    track: AndroidTrack,
    playbackState: PlaybackUiState,
    clock: PlaybackClockState,
    colors: ExpressiveNowPlayingColors,
    isLiked: Boolean,
    showQueue: Boolean,
    panelOpen: Boolean,
    isLandscape: Boolean = false,
    onScrubbingChanged: (Boolean) -> Unit,
    onSeekFraction: (Float) -> Unit,
    onShareInApp: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onToggleStar: () -> Unit,
    onOpenArtist: () -> Unit,
    onToggleRepeat: () -> Unit,
    onPrevious: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onToggleShuffle: () -> Unit,
    onOpenAudioControls: () -> Unit,
    onToggleQueue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalSonataStrings.current

    var sliderScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }
    val dur = clock.durationMs
    val pos = clock.positionMs
    val frac = if (dur > 0L) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
    val shownFrac = if (sliderScrubbing) scrubFraction else frac
    val shownMs = (shownFrac * dur).toLong()

    val subtitle = remember(track.artist, track.album, track.title) {
        val album = track.album.trim().orEmpty()
        if (album.isNotEmpty() && !album.equals(track.artist.trim(), ignoreCase = true)) {
            "${track.artist} - $album"
        } else {
            track.artist
        }
    }

    val contentPad = if (isLandscape) 10.dp else 30.dp
    val iconRowPad = if (isLandscape) 0.dp else 20.dp

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (!panelOpen) {
            // 1. Quick Action Row: Share (left) | Add to Playlist + Like Heart (right)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = iconRowPad)
                    .padding(top = 8.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onShareInApp,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = M3ShareNodesIcon,
                        contentDescription = strings.share,
                        tint = colors.onBackground,
                        modifier = Modifier.size(23.dp),
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onAddToPlaylist,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = M3AddCircleOutlineIcon,
                            contentDescription = strings.addToPlaylist,
                            tint = colors.onBackground,
                            modifier = Modifier.size(25.dp),
                        )
                    }
                    IconButton(
                        onClick = onToggleStar,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = if (isLiked) SonataIcons.HeartFilled else SonataIcons.Heart,
                            contentDescription = if (isLiked) strings.unlike else strings.like,
                            tint = colors.onBackground,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }

        // 2. Timestamps ABOVE thin clean progress slider
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = contentPad),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formatDurationMs(shownMs),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = colors.onBackgroundMuted,
            )
            Text(
                text = formatDurationMs(dur),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = colors.onBackgroundMuted,
            )
        }

        M3ExpressiveSeekBar(
            value = shownFrac,
            scrubbing = sliderScrubbing,
            activeColor = colors.onBackground,
            inactiveColor = colors.trackInactive,
            onValueChange = { f ->
                if (!sliderScrubbing) {
                    sliderScrubbing = true
                    onScrubbingChanged(true)
                    PlaybackService.setScrubbingModeEnabled(true)
                }
                scrubFraction = f
            },
            onValueChangeFinished = {
                onSeekFraction(scrubFraction)
                sliderScrubbing = false
                onScrubbingChanged(false)
                PlaybackService.setScrubbingModeEnabled(false)
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = contentPad),
        )
        DisposableEffect(Unit) {
            onDispose {
                if (sliderScrubbing) PlaybackService.setScrubbingModeEnabled(false)
            }
        }

        if (!panelOpen) {
            Spacer(Modifier.height(14.dp))

            // 3. Centered Track Title (+ inline [E] badge) & Artist - Album subtitle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = contentPad),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (track.isExplicit) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .border(1.5.dp, colors.onBackground, RoundedCornerShape(4.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "E",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = colors.onBackground,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                }
                MarqueeText(
                    text = track.title,
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    ),
                    color = colors.onBackground,
                    enabled = playbackState.isPlaying,
                    modifier = Modifier.widthIn(max = 310.dp),
                )
            }
            Spacer(Modifier.height(5.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Normal,
                    textAlign = TextAlign.Center,
                ),
                color = colors.onBackgroundMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(horizontal = contentPad)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onOpenArtist,
                    )
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
            Spacer(Modifier.height(22.dp))
        } else {
            Spacer(Modifier.height(10.dp))
        }

        // 4. Transport Row: equal horizontal spacing across Repeat · Previous · Play/Pause · Next · Shuffle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = iconRowPad),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val repeatIsAutoplay = playbackState.repeatMode == Player.REPEAT_MODE_OFF &&
                LocalNowPlayingExtras.current.settings.autoplayEnabled
            M3ToggleTransportIcon(
                icon = when {
                    playbackState.repeatMode == Player.REPEAT_MODE_ONE -> SonataIcons.RepeatOne
                    repeatIsAutoplay -> SonataIcons.RepeatAutoplay
                    else -> SonataIcons.Repeat
                },
                contentDescription = when {
                    playbackState.repeatMode == Player.REPEAT_MODE_ALL -> strings.repeatAll
                    playbackState.repeatMode == Player.REPEAT_MODE_ONE -> strings.repeatOne
                    repeatIsAutoplay -> strings.autoplay
                    else -> strings.repeatOff
                },
                active = playbackState.repeatMode != Player.REPEAT_MODE_OFF || repeatIsAutoplay,
                tint = colors.onBackground,
                onClick = onToggleRepeat,
            )
            IconButton(
                onClick = onPrevious,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = SonataIcons.SkipPrevious,
                    contentDescription = strings.previous,
                    tint = colors.onBackground,
                    modifier = Modifier.size(30.dp),
                )
            }
            val reduceMotion = LocalReduceAnimation.current
            val playCornerRadius by animateDpAsState(
                targetValue = if (playbackState.isPlaying) 22.dp else 36.dp,
                animationSpec = SonataMotion.snappySpec(reduceMotion),
                label = "m3NpPlayMorph",
            )
            Surface(
                onClick = onTogglePlayPause,
                shape = RoundedCornerShape(playCornerRadius),
                color = colors.onBackground,
                contentColor = colors.background,
                modifier = Modifier.size(72.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (playbackState.isPlaying) SonataIcons.Pause else SonataIcons.Play,
                        contentDescription = if (playbackState.isPlaying) strings.pause else strings.play,
                        tint = colors.background,
                        modifier = Modifier.size(34.dp),
                    )
                }
            }
            IconButton(
                onClick = onNext,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = SonataIcons.SkipNext,
                    contentDescription = strings.next,
                    tint = colors.onBackground,
                    modifier = Modifier.size(30.dp),
                )
            }
            M3ToggleTransportIcon(
                icon = SonataIcons.Shuffle,
                contentDescription = strings.shuffle,
                active = playbackState.shuffleEnabled,
                tint = colors.onBackground,
                onClick = onToggleShuffle,
            )
        }

        Spacer(Modifier.height(if (panelOpen) 10.dp else 22.dp))

        // 5. Clean Bottom Utility Bar (NO "Start Song Mix" button — Audio Controls left, Queue right)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = iconRowPad)
                .padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onOpenAudioControls,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = M3SpeakerOutputIcon,
                    contentDescription = strings.audioPipeline,
                    tint = colors.onBackground,
                    modifier = Modifier.size(24.dp),
                )
            }
            IconButton(
                onClick = onToggleQueue,
                modifier = Modifier.size(48.dp),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Icon(
                        imageVector = M3QueueLinesIcon,
                        contentDescription = strings.queue,
                        tint = colors.onBackground,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(23.dp),
                    )
                    if (showQueue) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 2.dp)
                                .size(4.dp)
                                .clip(CircleShape)
                                .background(colors.onBackground),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun M3ToggleTransportIcon(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    tint: Color,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (active) tint else tint.copy(alpha = 0.72f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(22.dp),
            )
            if (active) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 2.dp)
                        .size(4.dp)
                        .clip(CircleShape)
                        .background(tint),
                )
            }
        }
    }
}

// ── Minimalist Flat Seek Bar with Circular Thumb ─────────────────────────────

@Composable
private fun M3ExpressiveSeekBar(
    value: Float,
    scrubbing: Boolean,
    activeColor: Color,
    inactiveColor: Color,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val thumbRadius by animateDpAsState(
        targetValue = if (scrubbing) 9.dp else 7.dp,
        animationSpec = SonataMotion.snappySpec(LocalReduceAnimation.current),
        label = "m3SeekThumb",
    )
    var widthPx by remember { mutableFloatStateOf(1f) }

    Box(
        modifier = modifier
            .height(24.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val frac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    onValueChange(frac)
                    onValueChangeFinished()
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val frac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onValueChange(frac)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val frac = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onValueChange(frac)
                    },
                    onDragEnd = onValueChangeFinished,
                    onDragCancel = onValueChangeFinished,
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            widthPx = size.width.coerceAtLeast(1f)
            val cy = size.height / 2f
            val trackHeight = 2.6.dp.toPx()
            val radius = thumbRadius.toPx()
            val usableW = (size.width - radius * 2f).coerceAtLeast(1f)
            val clamped = value.coerceIn(0f, 1f)
            val thumbX = radius + clamped * usableW

            drawRoundRect(
                color = inactiveColor,
                topLeft = Offset(0f, cy - trackHeight / 2f),
                size = Size(size.width, trackHeight),
                cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
            )
            if (thumbX > 0f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(0f, cy - trackHeight / 2f),
                    size = Size(thumbX, trackHeight),
                    cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
                )
            }
            drawCircle(
                color = activeColor,
                radius = radius,
                center = Offset(thumbX, cy),
            )
        }
    }
}

// ── Crisp Minimalist Vector Icons ────────────────────────────────────────────

private val M3ChevronDownIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "m3_chevron_down",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.White),
            strokeLineWidth = 2.1f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(5.5f, 9f)
            lineTo(12f, 15.5f)
            lineTo(18.5f, 9f)
        }
    }.build()
}

private val M3CastIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "m3_cast",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(3f, 8.5f)
            verticalLineTo(6f)
            curveTo(3f, 4.9f, 3.9f, 4f, 5f, 4f)
            horizontalLineTo(19f)
            curveTo(20.1f, 4f, 21f, 4.9f, 21f, 6f)
            verticalLineTo(17f)
            curveTo(21f, 18.1f, 20.1f, 19f, 19f, 19f)
            horizontalLineTo(14.5f)
        }
        path(
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
        ) {
            moveTo(3f, 12.5f)
            curveTo(6.6f, 12.5f, 9.5f, 15.4f, 9.5f, 19f)
            moveTo(3f, 16f)
            curveTo(4.7f, 16f, 6f, 17.3f, 6f, 19f)
        }
        path(fill = SolidColor(Color.White)) {
            moveTo(3f, 19.2f)
            curveTo(3f, 18.5f, 3.5f, 18f, 4.2f, 18f)
            curveTo(4.9f, 18f, 5.4f, 18.5f, 5.4f, 19.2f)
            curveTo(5.4f, 19.9f, 4.9f, 20.4f, 4.2f, 20.4f)
            curveTo(3.5f, 20.4f, 3f, 19.9f, 3f, 19.2f)
            close()
        }
    }.build()
}

private val M3ShareNodesIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "m3_share_nodes",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            // Left node circle
            moveTo(8.5f, 12f)
            arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 3.5f, 12f)
            arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 8.5f, 12f)
            // Top-right node circle
            moveTo(20f, 6f)
            arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 15f, 6f)
            arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 20f, 6f)
            // Bottom-right node circle
            moveTo(20f, 18f)
            arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 15f, 18f)
            arcTo(2.5f, 2.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 20f, 18f)
            // Connecting arms
            moveTo(8.3f, 10.8f)
            lineTo(15.2f, 7.2f)
            moveTo(8.3f, 13.2f)
            lineTo(15.2f, 16.8f)
        }
    }.build()
}

private val M3AddCircleOutlineIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "m3_add_circle_outline",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(21f, 12f)
            arcTo(9f, 9f, 0f, isMoreThanHalf = true, isPositiveArc = true, 3f, 12f)
            arcTo(9f, 9f, 0f, isMoreThanHalf = true, isPositiveArc = true, 21f, 12f)
            moveTo(12f, 8f)
            verticalLineTo(16f)
            moveTo(8f, 12f)
            horizontalLineTo(16f)
        }
    }.build()
}

private val M3MicLyricsIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "m3_mic_lyrics",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            // Mic capsule head (top-right)
            moveTo(19f, 8.5f)
            arcTo(3.5f, 3.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 12f, 8.5f)
            arcTo(3.5f, 3.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 19f, 8.5f)
            // Capsule seam band
            moveTo(13.2f, 6.2f)
            lineTo(17.8f, 10.8f)
            // Tapered handle without intersecting strokes
            moveTo(12.6f, 10.2f)
            lineTo(5.2f, 16.9f)
            lineTo(7.1f, 18.8f)
            lineTo(13.8f, 11.4f)
        }
    }.build()
}

private val M3SpeakerOutputIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "m3_speaker_output",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            // Cabinet
            moveTo(6f, 4.5f)
            curveTo(6f, 3.67f, 6.67f, 3f, 7.5f, 3f)
            horizontalLineTo(16.5f)
            curveTo(17.33f, 3f, 18f, 3.67f, 18f, 4.5f)
            verticalLineTo(19.5f)
            curveTo(18f, 20.33f, 17.33f, 21f, 16.5f, 21f)
            horizontalLineTo(7.5f)
            curveTo(6.67f, 21f, 6f, 20.33f, 6f, 19.5f)
            close()
            // Woofer circle
            moveTo(15.2f, 14.8f)
            arcTo(3.2f, 3.2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 8.8f, 14.8f)
            arcTo(3.2f, 3.2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 15.2f, 14.8f)
        }
        // Tweeter & center dot
        path(fill = SolidColor(Color.White)) {
            moveTo(13.2f, 7.5f)
            arcTo(1.2f, 1.2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 10.8f, 7.5f)
            arcTo(1.2f, 1.2f, 0f, isMoreThanHalf = true, isPositiveArc = true, 13.2f, 7.5f)
            close()
            moveTo(13f, 14.8f)
            arcTo(1f, 1f, 0f, isMoreThanHalf = true, isPositiveArc = true, 11f, 14.8f)
            arcTo(1f, 1f, 0f, isMoreThanHalf = true, isPositiveArc = true, 13f, 14.8f)
            close()
        }
    }.build()
}

private val M3QueueLinesIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "m3_queue_lines",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            // Top pill outline bar + 2 lines below (matches Deezer queue icon)
            moveTo(5f, 6f)
            horizontalLineTo(19f)
            curveTo(20.1f, 6f, 21f, 6.9f, 21f, 8f)
            curveTo(21f, 9.1f, 20.1f, 10f, 19f, 10f)
            horizontalLineTo(5f)
            curveTo(3.9f, 10f, 3f, 9.1f, 3f, 8f)
            curveTo(3f, 6.9f, 3.9f, 6f, 5f, 6f)
            close()
            moveTo(4f, 14.5f)
            horizontalLineTo(20f)
            moveTo(4f, 19f)
            horizontalLineTo(20f)
        }
    }.build()
}
