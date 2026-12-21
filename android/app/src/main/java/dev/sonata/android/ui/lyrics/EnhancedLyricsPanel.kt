/*
 * Enhanced Synced Lyrics Panel for Sonata Android.
 *
 * Wraps Sonata's SteeredLyricClock and SweptKaraokeLyricText with:
 * - Per-line spring lift and held-note glow/contrast emphasis (bounded <= 1.0f scale)
 * - Depth-of-field blur on inactive verses (API 31+ RenderEffect, alpha fallback below)
 * - On-demand secondary translation & romanization lines via LyricsTranslator
 * - Clean minimal Translate control pill inside Lyrics view
 */
package dev.sonata.android.ui.lyrics

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import dev.sonata.android.adaptiveLiquidGlass
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.LocalReduceDynamicBlur
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.LyricsTranslator
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.ui.LYRIC_SYNC_LEAD_MS
import dev.sonata.android.ui.LyricsSkeleton
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SweptKaraokeLyricText
import dev.sonata.android.ui.components.DragHandleSide
import dev.sonata.android.ui.components.ReorderableColumn
import dev.sonata.android.ui.components.rememberDragLockNestedScrollConnection
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.viewmodel.LyricsProviderResult
import dev.sonata.android.viewmodel.LyricsUiState
import dev.sonata.android.viewmodel.lyricsProviderDisplayName
import kotlinx.coroutines.delay
import uniffi.sonata_android.AndroidLyricLine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val INSTRUMENTAL_BREAK_MIN_GAP_MS = 5_000L
internal const val LYRICS_AUTO_REALIGN_DELAY_MS = 5_000L

internal fun isParentheticalBackgroundLine(cleanText: String): Boolean {
    if (cleanText.length <= 2 || !cleanText.startsWith("(") || !cleanText.endsWith(")")) {
        return false
    }
    var depth = 0
    for (i in cleanText.indices) {
        when (cleanText[i]) {
            '(' -> depth += 1
            ')' -> {
                depth -= 1
                if (depth == 0 && i < cleanText.lastIndex) return false
                if (depth < 0) return false
            }
        }
    }
    return depth == 0
}

internal fun resolveWordEndMs(line: AndroidLyricLine, immediateNextStartMs: Long?): Long? {
    if (line.words.isEmpty()) return null
    val lineStartMs = (line.timeSecs * 1000.0).roundToLong().coerceAtLeast(0L)
    var maxEnd = 0L
    line.words.forEachIndexed { idx, w ->
        val startMs = (w.startSecs * 1000.0).roundToLong().coerceAtLeast(0L)
        val explicitEnd = w.endSecs?.let { (it * 1000.0).roundToLong() }
        val nextWordStart = line.words.getOrNull(idx + 1)?.let { (it.startSecs * 1000.0).roundToLong() }
        val endMs = when {
            explicitEnd != null && explicitEnd > startMs -> explicitEnd
            nextWordStart != null && nextWordStart > startMs -> nextWordStart
            else -> {
                val naturalTail = startMs + (w.text.trim().length * 95L).coerceIn(280L, 1_200L)
                if (immediateNextStartMs != null && immediateNextStartMs > startMs + 120L) {
                    minOf(naturalTail, immediateNextStartMs)
                } else {
                    naturalTail
                }
            }
        }
        if (endMs > maxEnd) maxEnd = endMs
    }
    return maxEnd.takeIf { it > lineStartMs }
}

internal fun resolveLyricLineEndMs(
    index: Int,
    lyrics: List<AndroidLyricLine>,
    cleanedLines: List<String>,
    durationMs: Long,
): Long {
    val line = lyrics[index]
    val cleanText = cleanedLines[index]
    val isBackground = isParentheticalBackgroundLine(cleanText)
    val lineStartMs = (line.timeSecs * 1000.0).roundToLong().coerceAtLeast(0L)
    val immediateNextStartMs = lyrics.getOrNull(index + 1)
        ?.let { (it.timeSecs * 1000.0).roundToLong() }

    val wordMaxEndMs = resolveWordEndMs(line, immediateNextStartMs)
    if (wordMaxEndMs != null) {
        return maxOf(wordMaxEndMs, lineStartMs + 250L)
    }

    val naturalDurMs = (cleanText.length * 85L).coerceIn(
        if (isBackground) 850L else 1_100L,
        if (isBackground) 2_800L else 5_200L,
    )
    if (isBackground) {
        val nextNonBgStartMs = ((index + 1) until lyrics.size)
            .firstOrNull { !isParentheticalBackgroundLine(cleanedLines[it]) }
            ?.let { (lyrics[it].timeSecs * 1000.0).roundToLong() }
        val naturalEnd = lineStartMs + naturalDurMs
        val capMs = immediateNextStartMs ?: nextNonBgStartMs
        return if (capMs != null && capMs > lineStartMs + 200L) {
            minOf(naturalEnd, capMs)
        } else {
            naturalEnd
        }
    }

    // For a lead line, transition directly at the next line's start unless the next line is a
    // genuinely simultaneous parenthetical ad-lib starting within 350ms of this line.
    val nextIsSimultaneousBg = immediateNextStartMs != null &&
        (index + 1) < cleanedLines.size &&
        isParentheticalBackgroundLine(cleanedLines[index + 1]) &&
        (immediateNextStartMs - lineStartMs) <= 350L

    val targetNextStartMs = if (nextIsSimultaneousBg) {
        ((index + 2) until lyrics.size)
            .firstOrNull { !isParentheticalBackgroundLine(cleanedLines[it]) }
            ?.let { (lyrics[it].timeSecs * 1000.0).roundToLong() }
            ?: immediateNextStartMs
    } else {
        immediateNextStartMs
    } ?: durationMs.takeIf { it > lineStartMs + 500L } ?: (lineStartMs + naturalDurMs)

    return if (targetNextStartMs - lineStartMs > 6_000L) {
        minOf(targetNextStartMs, lineStartMs + naturalDurMs.coerceAtLeast(2_200L))
    } else {
        maxOf(targetNextStartMs, lineStartMs + 350L)
    }
}

/**
 * Resolves the primary scroll/focus lyric index strictly across normal (non-parenthetical) lines.
 *
 * Parenthetical `(...)` background vocals never hijack the scroll anchor, preventing jarring
 * up/down list jumps while ad-libs or echoes are sung; playback stays anchored on the active
 * normal line and advances smoothly to the next normal line.
 */
internal fun resolveActiveLyricIndex(
    lyrics: List<AndroidLyricLine>,
    cleanedLines: List<String>,
    posMs: Long,
): Int {
    if (lyrics.isEmpty()) return -1
    var lastLead = -1
    for (i in lyrics.indices) {
        if (isParentheticalBackgroundLine(cleanedLines[i])) continue
        val startMs = (lyrics[i].timeSecs * 1000.0).roundToLong()
        if (startMs <= posMs) {
            lastLead = i
        } else {
            break
        }
    }
    if (lastLead >= 0) return lastLead
    val firstLead = lyrics.indices.firstOrNull { !isParentheticalBackgroundLine(cleanedLines[it]) }
    return firstLead ?: lyrics.indexOfLast { (it.timeSecs * 1000.0).roundToLong() <= posMs }.coerceAtLeast(0)
}

internal fun isLyricLineActive(
    index: Int,
    activeIndex: Int,
    posMs: Long,
    lineStartMs: Long,
    lineEndMs: Long,
    isBackground: Boolean,
    isCounter: Boolean,
    @Suppress("UNUSED_PARAMETER") lyrics: List<AndroidLyricLine>,
    @Suppress("UNUSED_PARAMETER") cleanedLines: List<String>,
): Boolean {
    if (isBackground) {
        return posMs in lineStartMs..lineEndMs
    }
    if (index == activeIndex) return true
    return isCounter && posMs in lineStartMs..lineEndMs
}

internal fun nextLyricsControlsVisibility(
    accumulatedDeltaPx: Float,
    scrollDeltaY: Float,
    thresholdPx: Float,
): Pair<Float, Boolean?> {
    if (abs(scrollDeltaY) < 0.5f) return accumulatedDeltaPx to null
    val base = if (accumulatedDeltaPx != 0f && (accumulatedDeltaPx > 0f) != (scrollDeltaY > 0f)) {
        0f
    } else {
        accumulatedDeltaPx
    }
    val next = base + scrollDeltaY
    return when {
        next <= -thresholdPx -> 0f to false
        next >= thresholdPx -> 0f to true
        else -> next to null
    }
}

private fun easedDotWindow(t: Float, winStart: Float, winEnd: Float): Float {
    if (t <= winStart) return 0f
    if (t >= winEnd) return 1f
    val local = (t - winStart) / (winEnd - winStart).coerceAtLeast(0.001f)
    return (0.5f - 0.5f * cos(PI.toFloat() * local)).coerceIn(0f, 1f)
}

internal fun instrumentalDotAlphas(
    posMs: Long,
    gapStartMs: Long,
    gapEndMs: Long,
): Triple<Float, Float, Float> {
    if (gapEndMs <= gapStartMs || posMs < gapStartMs || posMs >= gapEndMs) {
        return Triple(0f, 0f, 0f)
    }
    val t = ((posMs - gapStartMs).toFloat() / (gapEndMs - gapStartMs).toFloat()).coerceIn(0f, 1f)
    return Triple(
        easedDotWindow(t, 0f, 0.42f),
        easedDotWindow(t, 0.28f, 0.72f),
        easedDotWindow(t, 0.58f, 1.0f),
    )
}

internal fun effectiveLyricsPositionMs(positionMs: Long, offsetMs: Long): Long =
    (positionMs - offsetMs).coerceAtLeast(0L)

internal fun lyricSeekTargetMs(lineStartMs: Long, offsetMs: Long): Long =
    (lineStartMs + offsetMs).coerceAtLeast(0L)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EnhancedLyricsPanel(
    trackId: String,
    lyrics: List<AndroidLyricLine>,
    lyricsLoading: Boolean,
    clockMs: State<Long>,
    clock: PlaybackClockState,
    lyricsBlurEnabled: Boolean,
    translationEnabled: Boolean,
    translationLang: String,
    romanizationEnabled: Boolean,
    offsetMs: Long,
    sourceLabel: String = "",
    activeProviderKey: String = "",
    lyricsAlignedByVerse: Boolean = false,
    onToggleTranslation: () -> Unit,
    onToggleRomanization: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onStepOffsetMs: (Long) -> Unit,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier,
    prioritizeWordSync: Boolean = dev.sonata.android.LocalNowPlayingExtras.current.settings.prioritizeWordSync,
    fontFamily: FontFamily = FontFamily.Default,
    onOpenSourceInfo: (() -> Unit)? = null,
    onLongPressLine: ((Int) -> Unit)? = null,
    controlsVisible: Boolean = true,
    onControlsVisibilityChange: (Boolean) -> Unit = {},
) {
    val currentControlsVisible by rememberUpdatedState(controlsVisible)
    val currentOnControlsVisibilityChange by rememberUpdatedState(onControlsVisibilityChange)

    if (lyricsLoading) {
        LyricsSkeleton(modifier = modifier.fillMaxSize())
        return
    }
    if (lyrics.isEmpty()) {
        Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.noLyricsAvailable,
                style = MaterialTheme.typography.titleMedium,
                color = Color.White.copy(alpha = 0.62f),
                textAlign = TextAlign.Center,
            )
        }
        return
    }

    val reduceBlur = LocalReduceDynamicBlur.current
    val effectiveBlur = lyricsBlurEnabled && !reduceBlur
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    var panelHeightPx by remember { mutableIntStateOf(0) }
    var isUserDragging by remember { mutableStateOf(false) }
    var autoFollow by remember(trackId, activeProviderKey) { mutableStateOf(true) }
    var manualScrollTick by remember(trackId, activeProviderKey) { mutableIntStateOf(0) }
    val strings = LocalSonataStrings.current
    val translatorTrackKey = remember(trackId, activeProviderKey) {
        if (activeProviderKey.isBlank()) trackId else "$trackId|$activeProviderKey"
    }

    val cleanedLines = remember(lyrics) {
        lyrics.map { line ->
            line.text.trim()
                .removePrefix("v2:").removePrefix("V2:")
                .removePrefix("v1:").removePrefix("V1:")
                .removePrefix("bg:").removePrefix("BG:")
                .trim()
        }
    }
    val hasDuets = remember(lyrics) {
        lyrics.any {
            val trimmed = it.text.trim()
            it.isCounterVoice ||
                trimmed.startsWith("v2:", ignoreCase = true) ||
                trimmed.startsWith("bg:", ignoreCase = true)
        }
    }

    // On-demand translation & romanization via LyricsTranslator
    var translatedLines by remember(translatorTrackKey, translationLang) { mutableStateOf<List<String>?>(null) }
    var romanizedLines by remember(translatorTrackKey) { mutableStateOf<List<String>?>(null) }

    LaunchedEffect(translatorTrackKey, translationEnabled, translationLang, cleanedLines) {
        if (translationEnabled && cleanedLines.isNotEmpty() && translatedLines == null) {
            translatedLines = LyricsTranslator.translateLines(translatorTrackKey, cleanedLines, translationLang)
        }
    }
    LaunchedEffect(translatorTrackKey, romanizationEnabled, cleanedLines) {
        if (romanizationEnabled && cleanedLines.isNotEmpty() && romanizedLines == null) {
            romanizedLines = LyricsTranslator.romanizeLines(translatorTrackKey, cleanedLines)
        }
    }

    val isSyncedLyrics = remember(lyrics) {
        lyrics.isNotEmpty() &&
            lyrics.none { it.timeSecs < 0.0 } &&
            lyrics.any { it.timeSecs > 0.0 || it.words.any { w -> w.startSecs > 0.0 } } &&
            (lyrics.size < 2 || lyrics.map { (it.timeSecs * 100.0).toLong() }.distinct().size >= 2)
    }

    // Offset-adjusted clock state read strictly inside derivedStateOf / draw
    val adjustedClockMs = remember(clockMs, offsetMs) {
        derivedStateOf { effectiveLyricsPositionMs(clockMs.value, offsetMs) }
    }

    val activeIndex by remember(lyrics, cleanedLines, adjustedClockMs, isSyncedLyrics) {
        derivedStateOf {
            if (!isSyncedLyrics) return@derivedStateOf -1
            val pos = adjustedClockMs.value + LYRIC_SYNC_LEAD_MS
            resolveActiveLyricIndex(lyrics, cleanedLines, pos)
        }
    }

    val lineEndTimesMs = remember(lyrics, cleanedLines, clock.durationMs, isSyncedLyrics) {
        if (!isSyncedLyrics) {
            emptyList()
        } else {
            List(lyrics.size) { idx ->
                resolveLyricLineEndMs(idx, lyrics, cleanedLines, clock.durationMs)
            }
        }
    }

    val introGapEndMs = remember(lyrics, isSyncedLyrics) {
        if (!isSyncedLyrics || lyrics.isEmpty()) {
            null
        } else {
            val firstStartMs = (lyrics[0].timeSecs * 1000.0).roundToLong()
            if (firstStartMs >= INSTRUMENTAL_BREAK_MIN_GAP_MS) firstStartMs else null
        }
    }
    val introItemOffset = if (introGapEndMs != null) 1 else 0

    val gapAfterIndices = remember(lyrics, lineEndTimesMs, isSyncedLyrics) {
        if (!isSyncedLyrics || lyrics.size < 2) {
            emptyMap()
        } else {
            val gaps = HashMap<Int, Pair<Long, Long>>()
            var runningMaxEndMs = 0L
            for (i in 0 until lyrics.size - 1) {
                val curEndMs = lineEndTimesMs[i]
                runningMaxEndMs = maxOf(runningMaxEndMs, curEndMs)
                val nextStartMs = (lyrics[i + 1].timeSecs * 1000.0).roundToLong()
                if (nextStartMs - runningMaxEndMs >= INSTRUMENTAL_BREAK_MIN_GAP_MS) {
                    gaps[i] = runningMaxEndMs to nextStartMs
                }
            }
            gaps
        }
    }

    LaunchedEffect(listState.interactionSource) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    isUserDragging = true
                    autoFollow = false
                    manualScrollTick += 1
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    isUserDragging = false
                    manualScrollTick += 1
                }
            }
        }
    }

    val isScrollInProgress by remember(listState) {
        derivedStateOf { listState.isScrollInProgress }
    }
    val hasPanelLayout = panelHeightPx > 0

    LaunchedEffect(
        isSyncedLyrics,
        autoFollow,
        isUserDragging,
        isScrollInProgress,
        manualScrollTick,
    ) {
        if (!isSyncedLyrics || autoFollow || isUserDragging || isScrollInProgress) {
            return@LaunchedEffect
        }
        delay(LYRICS_AUTO_REALIGN_DELAY_MS)
        if (!isUserDragging && !listState.isScrollInProgress) {
            autoFollow = true
        }
    }

    LaunchedEffect(
        activeIndex,
        lyrics.size,
        hasPanelLayout,
        isSyncedLyrics,
        autoFollow,
        isUserDragging,
        introItemOffset,
    ) {
        if (!isSyncedLyrics ||
            !autoFollow ||
            isUserDragging ||
            listState.isScrollInProgress ||
            !hasPanelLayout ||
            activeIndex !in lyrics.indices
        ) {
            return@LaunchedEffect
        }
        val targetListIndex = activeIndex + introItemOffset
        val info = listState.layoutInfo
        val span = (info.viewportEndOffset - info.viewportStartOffset).coerceAtLeast(1)
        val anchor = info.viewportStartOffset + (span * 0.38f).roundToInt()
        val visible = info.visibleItemsInfo.firstOrNull { it.index == targetListIndex }
        if (visible != null) {
            val delta = (visible.offset + visible.size / 2 - anchor).toFloat()
            if (abs(delta) > 3f) {
                listState.animateScrollBy(delta, tween(340, easing = FastOutSlowInEasing))
            }
        } else {
            listState.scrollToItem(targetListIndex, -(span * 0.32f).roundToInt())
            withFrameNanos { }
            if (!autoFollow || isUserDragging) return@LaunchedEffect
            val updated = listState.layoutInfo
            val target = updated.visibleItemsInfo.firstOrNull { it.index == targetListIndex }
            if (target != null) {
                val delta = (target.offset + target.size / 2 - anchor).toFloat()
                if (abs(delta) > 3f) {
                    listState.animateScrollBy(delta, tween(300, easing = FastOutSlowInEasing))
                }
            }
        }
    }

    val topPadDp = with(density) {
        ((panelHeightPx * 0.12f).roundToInt().coerceAtLeast(16)).toDp()
    }.coerceIn(16.dp, 72.dp)
    val bottomPadDp = with(density) {
        ((panelHeightPx * 0.56f).roundToInt().coerceAtLeast(1)).toDp()
    }.coerceAtLeast(180.dp)

    val isScrolling by remember(listState) {
        derivedStateOf { listState.isScrollInProgress }
    }
    val headlineStyle = MaterialTheme.typography.headlineMedium
    val haptics = LocalHapticFeedback.current
    val lyricsScrollConnection = remember(density) {
        val thresholdPx = with(density) { 12.dp.toPx() }
        var accumulatedDeltaPx = 0f
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    if (abs(available.y) > 0.5f) {
                        // Disable auto-follow synchronously before AnimatedVisibility resizes
                        // the viewport or DragInteraction.Start is collected asynchronously.
                        autoFollow = false
                        manualScrollTick += 1
                    }
                    val (nextAccum, visibility) = nextLyricsControlsVisibility(
                        accumulatedDeltaPx = accumulatedDeltaPx,
                        scrollDeltaY = available.y,
                        thresholdPx = thresholdPx,
                    )
                    accumulatedDeltaPx = nextAccum
                    if (visibility != null) {
                        currentOnControlsVisibilityChange(visibility)
                    }
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source == NestedScrollSource.UserInput &&
                    (abs(consumed.y) > 0.5f || abs(available.y) > 0.5f)
                ) {
                    autoFollow = false
                    manualScrollTick += 1
                }
                return Offset.Zero
            }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isWidePane = maxWidth >= 460.dp
        val horizontalPad = if (isWidePane) 28.dp else 20.dp
        val mainFontSp = if (isWidePane) 32.sp else 28.sp
        val mainLineHeightSp = if (isWidePane) 40.sp else 35.sp
        val bgFontSp = if (isWidePane) 23.sp else 20.sp
        val bgLineHeightSp = if (isWidePane) 29.sp else 25.sp

        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onSizeChanged { panelHeightPx = it.height },
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithCache {
                            val topFade = 16.dp.toPx().coerceAtMost(size.height * 0.12f)
                            val bottomFade = 44.dp.toPx().coerceAtMost(size.height * 0.22f)
                            val mask = Brush.verticalGradient(
                                0f to Color.Transparent,
                                (topFade / size.height.coerceAtLeast(1f)).coerceIn(0.01f, 0.15f) to Color.Black,
                                (1f - bottomFade / size.height.coerceAtLeast(1f)).coerceIn(0.75f, 0.99f) to Color.Black,
                                1f to Color.Transparent,
                            )
                            onDrawWithContent {
                                drawContent()
                                drawRect(brush = mask, blendMode = BlendMode.DstIn)
                            }
                        },
                ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(lyricsScrollConnection),
                    contentPadding = PaddingValues(
                        top = topPadDp,
                        bottom = bottomPadDp,
                        start = horizontalPad,
                        end = horizontalPad,
                    ),
                    verticalArrangement = Arrangement.spacedBy(if (isWidePane) 22.dp else 18.dp),
                ) {
                    if (introGapEndMs != null) {
                        item(key = "intro_gap", contentType = "instrumental_gap") {
                            InstrumentalBreakDots(
                                gapStartMs = 0L,
                                gapEndMs = introGapEndMs,
                                clockMs = adjustedClockMs,
                                isCounter = false,
                            )
                        }
                    }
                    itemsIndexed(
                        items = lyrics,
                        key = { idx, line -> "${idx}_${line.timeSecs}" },
                        contentType = { _, _ -> "lyric_line" },
                    ) { index, line ->
                        val dist = abs(index - activeIndex)
                        val rawTrimmed = line.text.trim()
                        val isCounter = line.isCounterVoice ||
                            rawTrimmed.startsWith("v2:", ignoreCase = true) ||
                            rawTrimmed.startsWith("bg:", ignoreCase = true)
                        val cleanText = cleanedLines[index]
                        val isBackground = isParentheticalBackgroundLine(cleanText)

                        val lineStartMs = (line.timeSecs * 1000.0).roundToLong().coerceAtLeast(0L)
                        val nextStartMs = lineEndTimesMs.getOrElse(index) { lineStartMs + 3_000L }

                        val isActive by remember(
                            index,
                            lineStartMs,
                            nextStartMs,
                            isBackground,
                            isCounter,
                            adjustedClockMs,
                            isSyncedLyrics,
                            lyrics,
                            cleanedLines,
                        ) {
                            derivedStateOf {
                                if (!isSyncedLyrics) {
                                    true
                                } else {
                                    val pos = adjustedClockMs.value + LYRIC_SYNC_LEAD_MS
                                    isLyricLineActive(
                                        index = index,
                                        activeIndex = activeIndex,
                                        posMs = pos,
                                        lineStartMs = lineStartMs,
                                        lineEndMs = nextStartMs,
                                        isBackground = isBackground,
                                        isCounter = isCounter,
                                        lyrics = lyrics,
                                        cleanedLines = cleanedLines,
                                    )
                                }
                            }
                        }

                        val interactionSource = remember { MutableInteractionSource() }
                        val isPressed by interactionSource.collectIsPressedAsState()

                        val liftTargetPx = with(density) { (if (isActive && !isBackground) (-2).dp else 0.dp).toPx() }
                        val liftPx by animateFloatAsState(
                            targetValue = liftTargetPx,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessLow,
                            ),
                            label = "lyricLift",
                        )
                        // Never scale above 1.0f so full-width lines never clip horizontally.
                        // Keep parenthetical background vocals scale-stable so they never shift layout.
                        val rowScale by animateFloatAsState(
                            targetValue = when {
                                isPressed -> 0.96f
                                isBackground -> 1.0f
                                isActive -> 1.0f
                                else -> 0.94f
                            },
                            animationSpec = tween(360, easing = FastOutSlowInEasing),
                            label = "lyricScale",
                        )
                        val rowAlpha by animateFloatAsState(
                            targetValue = when {
                                isBackground && isActive -> 0.92f
                                isBackground && dist <= 1 -> 0.54f
                                isActive -> 1.0f
                                dist == 1 -> 0.62f
                                dist == 2 -> 0.42f
                                else -> 0.26f
                            },
                            animationSpec = tween(280),
                            label = "lyricAlpha",
                        )
                        val blurDp = if (effectiveBlur && !isActive && !isScrolling && !(isBackground && dist <= 1)) {
                            when (dist) {
                                1 -> 1.2.dp
                                2 -> 2.2.dp
                                else -> 3.4.dp
                            }
                        } else {
                            0.dp
                        }

                        val baseStyle = remember(
                            isBackground,
                            isCounter,
                            bgFontSp,
                            mainFontSp,
                            bgLineHeightSp,
                            mainLineHeightSp,
                            headlineStyle,
                            fontFamily,
                        ) {
                            headlineStyle.copy(
                                fontFamily = fontFamily,
                                fontSize = if (isBackground) bgFontSp else mainFontSp,
                                lineHeight = if (isBackground) bgLineHeightSp else mainLineHeightSp,
                                fontWeight = if (isBackground) FontWeight.SemiBold else FontWeight.Bold,
                                fontStyle = if (isBackground) FontStyle.Italic else FontStyle.Normal,
                                textAlign = if (isCounter) TextAlign.End else TextAlign.Start,
                                textDirection = TextDirection.Content,
                            )
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = if (hasDuets && isCounter) 28.dp else 0.dp,
                                    end = if (hasDuets && !isCounter) 28.dp else 0.dp,
                                )
                                .graphicsLayer {
                                    translationY = liftPx
                                    scaleX = rowScale
                                    scaleY = rowScale
                                    alpha = rowAlpha
                                    transformOrigin = TransformOrigin(if (isCounter) 1f else 0f, 0.5f)
                                    clip = false
                                }
                                .then(
                                    if (blurDp >= 0.5.dp && !reduceBlur) {
                                        Modifier.blur(blurDp, BlurredEdgeTreatment.Unbounded)
                                    } else {
                                        Modifier
                                    },
                                )
                                .then(
                                    if (isSyncedLyrics || onLongPressLine != null) {
                                        Modifier.combinedClickable(
                                            interactionSource = interactionSource,
                                            indication = null,
                                            onClick = {
                                                if (isSyncedLyrics) {
                                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    autoFollow = true
                                                    onSeekTo(lyricSeekTargetMs(lineStartMs, offsetMs))
                                                } else {
                                                    currentOnControlsVisibilityChange(!currentControlsVisible)
                                                }
                                            },
                                            onLongClick = onLongPressLine?.let { cb ->
                                                {
                                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    cb(index)
                                                }
                                            },
                                        )
                                    } else {
                                        Modifier
                                    },
                                )
                                .padding(vertical = 4.dp),
                            horizontalAlignment = if (isCounter) Alignment.End else Alignment.Start,
                        ) {
                            if (prioritizeWordSync && isSyncedLyrics) {
                                SweptKaraokeLyricText(
                                    text = cleanText,
                                    lineStartMs = lineStartMs,
                                    lineEndMs = nextStartMs,
                                    words = line.words,
                                    clockMs = adjustedClockMs,
                                    style = baseStyle,
                                    active = isActive,
                                    featherDp = 28.dp,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                val lineStyle = if (isActive) {
                                    baseStyle.copy(
                                        shadow = androidx.compose.ui.graphics.Shadow(
                                            color = Color.White.copy(alpha = 0.30f),
                                            offset = androidx.compose.ui.geometry.Offset.Zero,
                                            blurRadius = 16f,
                                        ),
                                    )
                                } else {
                                    baseStyle
                                }
                                Text(
                                    text = cleanText,
                                    style = lineStyle,
                                    color = if (isActive) Color.White else Color(0xFF98989F).copy(alpha = 0.34f),
                                    softWrap = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }

                            if (romanizationEnabled) {
                                val rom = romanizedLines?.getOrNull(index)
                                if (!rom.isNullOrBlank() && !rom.equals(cleanText, ignoreCase = true)) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = rom,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontFamily = fontFamily,
                                            fontSize = 15.sp,
                                            lineHeight = 20.sp,
                                            fontWeight = FontWeight.Medium,
                                            textDirection = TextDirection.Content,
                                        ),
                                        color = Color.White.copy(alpha = if (isActive) 0.80f else 0.54f),
                                        textAlign = if (isCounter) TextAlign.End else TextAlign.Start,
                                        softWrap = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }

                            if (translationEnabled) {
                                val trans = translatedLines?.getOrNull(index)
                                if (!trans.isNullOrBlank() && !trans.equals(cleanText, ignoreCase = true)) {
                                    Spacer(Modifier.height(3.dp))
                                    Text(
                                        text = trans,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontFamily = fontFamily,
                                            fontSize = 15.sp,
                                            lineHeight = 20.sp,
                                            fontWeight = FontWeight.Normal,
                                            textDirection = TextDirection.Content,
                                        ),
                                        color = Color.White.copy(alpha = if (isActive) 0.88f else 0.58f),
                                        textAlign = if (isCounter) TextAlign.End else TextAlign.Start,
                                        softWrap = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                            gapAfterIndices[index]?.let { (gapStartMs, gapEndMs) ->
                                Spacer(Modifier.height(10.dp))
                                InstrumentalBreakDots(
                                    gapStartMs = gapStartMs,
                                    gapEndMs = gapEndMs,
                                    clockMs = adjustedClockMs,
                                    isCounter = isCounter,
                                )
                            }
                        }
                    }
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = isSyncedLyrics && !autoFollow,
                    enter = fadeIn(tween(180)) + slideInVertically(tween(200)) { -it / 2 },
                    exit = fadeOut(tween(150)) + slideOutVertically(tween(150)) { -it / 2 },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 10.dp),
                ) {
                    Surface(
                        onClick = { autoFollow = true },
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.56f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.90f)),
                            )
                            Text(
                                text = strings.syncLyrics,
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = Color.White.copy(alpha = 0.92f),
                            )
                        }
                    }
                }
                } // end masked scroll Box

                // Bottom-left floating Globe / Romanize Liquid Glass circle
                androidx.compose.animation.AnimatedVisibility(
                    visible = controlsVisible,
                    enter = fadeIn(tween(220)),
                    exit = fadeOut(tween(260)),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 6.dp, bottom = 10.dp),
                ) {
                    LyricsFloatingGlassButton(
                        icon = LyricsGlobeIcon,
                        contentDescription = strings.romanizeLyrics,
                        active = romanizationEnabled,
                        onClick = onToggleRomanization,
                    )
                }

                // Bottom-center subtle Sonata Verse v1 badge when plain lyrics were aligned offline
                androidx.compose.animation.AnimatedVisibility(
                    visible = controlsVisible && lyricsAlignedByVerse,
                    enter = fadeIn(tween(220)),
                    exit = fadeOut(tween(260)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 16.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.14f))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = strings.lyricsVerseBadge,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            color = Color.White.copy(alpha = 0.85f),
                            maxLines = 1,
                        )
                    }
                }

                // Bottom-right floating Translate (文A) Liquid Glass circle
                androidx.compose.animation.AnimatedVisibility(
                    visible = controlsVisible,
                    enter = fadeIn(tween(220)),
                    exit = fadeOut(tween(260)),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 6.dp, bottom = 10.dp),
                ) {
                    LyricsFloatingGlassButton(
                        icon = SonataIcons.Translate,
                        contentDescription = strings.translateLyrics,
                        active = translationEnabled,
                        onClick = onToggleTranslation,
                    )
                }
            }
        }
    }
}

@Composable
private fun LyricsFloatingGlassButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(44.dp)
            .then(
                if (active) {
                    Modifier.drawBehind {
                        val glowRadius = size.maxDimension * 0.66f
                        drawCircle(
                            brush = Brush.radialGradient(
                                0f to Color.White.copy(alpha = 0.09f),
                                0.55f to Color.White.copy(alpha = 0.035f),
                                1f to Color.Transparent,
                                center = center,
                                radius = glowRadius,
                            ),
                            radius = glowRadius,
                        )
                    }
                } else {
                    Modifier
                },
            )
            .background(
                color = if (active) Color.White.copy(alpha = 0.18f) else Color(0xFF141418).copy(alpha = 0.56f),
                shape = CircleShape,
            )
            .clip(CircleShape)
            .border(
                width = if (active) 1.dp else 0.75.dp,
                color = if (active) Color.White.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.22f),
                shape = CircleShape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (active) Color.White else Color.White.copy(alpha = 0.84f),
            modifier = Modifier.size(20.dp),
        )
    }
}

private val LyricsGlobeIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "LyricsGlobe",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(12f, 3f)
            arcTo(9f, 9f, 0f, true, true, 11.99f, 3f)
            close()
            moveTo(3.5f, 9f)
            lineTo(20.5f, 9f)
            moveTo(3.5f, 15f)
            lineTo(20.5f, 15f)
            moveTo(12f, 3f)
            curveTo(14.8f, 6.2f, 14.8f, 17.8f, 12f, 21f)
            moveTo(12f, 3f)
            curveTo(9.2f, 6.2f, 9.2f, 17.8f, 12f, 21f)
        }
    }.build()
}

@Composable
private fun InstrumentalBreakDots(
    gapStartMs: Long,
    gapEndMs: Long,
    clockMs: State<Long>,
    isCounter: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = if (isCounter) {
            Arrangement.spacedBy(8.dp, Alignment.End)
        } else {
            Arrangement.spacedBy(8.dp, Alignment.Start)
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (dotIndex in 0 until 3) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .graphicsLayer {
                        val (a0, a1, a2) = instrumentalDotAlphas(clockMs.value, gapStartMs, gapEndMs)
                        val level = when (dotIndex) {
                            0 -> a0
                            1 -> a1
                            else -> a2
                        }
                        val active = clockMs.value in gapStartMs until gapEndMs
                        alpha = if (active) 0.20f + 0.74f * level else 0.16f
                        val s = if (active) 0.78f + 0.34f * level else 0.75f
                        scaleX = s
                        scaleY = s
                    }
                    .clip(CircleShape)
                    .background(Color.White),
            )
        }
    }
}

/**
 * Compact, theme-aware Lyric Provider button placed at the far right of the top track header
 * on the Now Playing Lyrics screen across all 3 themes (Basic, Crimson Reliquary, Material 3).
 */
@Composable
internal fun LyricsProviderHeaderButton(
    lyricsState: LyricsUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = true,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val designTheme = tokens.designTheme
    val activeProvider = lyricsState.activeProvider
    val providerCount = lyricsState.lyricsProviders.size
    val isFetching = lyricsState.isLoadingLyricsProviders || lyricsState.lyricsLoading

    val buttonShape = when (designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(10.dp)
        DesignTheme.MATERIAL_3 -> RoundedCornerShape(14.dp)
        DesignTheme.BASIC -> CircleShape
    }
    val containerColor = when (designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> Color(0xFF1C0E14).copy(alpha = 0.78f)
        DesignTheme.MATERIAL_3 -> Color.White.copy(alpha = 0.16f)
        DesignTheme.BASIC -> Color.White.copy(alpha = 0.15f)
    }
    val borderColor = when (designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> tokens.petalLavender.copy(alpha = 0.52f)
        DesignTheme.MATERIAL_3 -> Color.White.copy(alpha = 0.24f)
        DesignTheme.BASIC -> Color.White.copy(alpha = 0.26f)
    }
    val iconTint = when (designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> tokens.petalLavender
        else -> Color.White
    }

    val labelText = activeProvider?.providerName?.takeIf { it.isNotBlank() }
        ?: strings.lyricsProviderAction

    Box(
        modifier = modifier
            .heightIn(min = if (compact) 34.dp else 38.dp)
            .widthIn(max = if (compact) 114.dp else 148.dp)
            .adaptiveLiquidGlass(
                shape = buttonShape,
                fallbackColor = containerColor,
            )
            .clip(buttonShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = if (compact) 10.dp else 12.dp,
                vertical = if (compact) 6.dp else 7.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (isFetching && activeProvider == null) {
                CircularProgressIndicator(
                    color = iconTint,
                    strokeWidth = 1.75.dp,
                    modifier = Modifier.size(13.dp),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.LyricsQuote,
                    contentDescription = strings.lyricsProviderButtonCd,
                    tint = iconTint,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = labelText,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = if (compact) 11.5.sp else 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (providerCount > 1) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(
                            if (designTheme == DesignTheme.CRIMSON_RELIQUARY) {
                                tokens.petalLavender.copy(alpha = 0.24f)
                            } else {
                                Color.White.copy(alpha = 0.22f)
                            },
                        )
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = providerCount.toString(),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = Color.White,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * Theme-consistent modal bottom sheet listing every lyric provider fetched in parallel
 * for the current track, with sync badges, line counts, active selection checkmark,
 * and live provider switching.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LyricsProviderPickerSheet(
    lyricsState: LyricsUiState,
    onSelectProvider: (String) -> Unit,
    onDismiss: () -> Unit,
    providerOrder: List<String> = SonataPreferences.DEFAULT_LYRICS_PROVIDER_ORDER,
    onReorderProviders: (List<String>) -> Unit = {},
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val designTheme = tokens.designTheme
    var isDraggingProvider by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { !isDraggingProvider },
    )

    val containerColor = when (designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> Color(0xFF120A0D)
        DesignTheme.MATERIAL_3 -> tokens.eclipseSurface
        DesignTheme.BASIC -> Color(0xFF14151A)
    }
    val contentColor = when (designTheme) {
        DesignTheme.MATERIAL_3 -> tokens.onSurfacePrimary
        else -> Color.White
    }
    val mutedColor = when (designTheme) {
        DesignTheme.MATERIAL_3 -> tokens.onSurfaceSecondary
        else -> Color.White.copy(alpha = 0.68f)
    }
    val accentColor = when (designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> tokens.petalLavender
        DesignTheme.MATERIAL_3 -> tokens.petalLavender
        DesignTheme.BASIC -> Color.White
    }
    val cardShape = when (designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(14.dp)
        DesignTheme.MATERIAL_3 -> RoundedCornerShape(18.dp)
        DesignTheme.BASIC -> RoundedCornerShape(14.dp)
    }
    val sheetTitleFont = if (designTheme == DesignTheme.CRIMSON_RELIQUARY) FontFamily.Serif else FontFamily.Default

    val orderedIds = remember(providerOrder, lyricsState.lyricsProviders) {
        val base = SonataPreferences.sanitizeLyricsProviderOrder(providerOrder).toMutableList()
        for (p in lyricsState.lyricsProviders) {
            val clean = p.providerId.trim().lowercase()
            if (clean.isNotEmpty() && base.none { it.equals(clean, ignoreCase = true) }) {
                base.add(clean)
            }
        }
        base.toList()
    }
    val providersById = remember(lyricsState.lyricsProviders) {
        lyricsState.lyricsProviders.associateBy { it.providerId.trim().lowercase() }
    }
    val isDefaultOrder = orderedIds.take(SonataPreferences.DEFAULT_LYRICS_PROVIDER_ORDER.size) ==
        SonataPreferences.DEFAULT_LYRICS_PROVIDER_ORDER

    val sheetDragLock = rememberDragLockNestedScrollConnection { isDraggingProvider }

    ModalBottomSheet(
        onDismissRequest = { if (!isDraggingProvider) onDismiss() },
        sheetState = sheetState,
        containerColor = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .nestedScroll(sheetDragLock)
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 22.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.lyricsProviderSheetTitle,
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontFamily = sheetTitleFont,
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp,
                        ),
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = strings.lyricsProviderPriorityHint,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                        color = mutedColor,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(10.dp))
                if (!isDefaultOrder) {
                    TextButton(
                        onClick = { onReorderProviders(SonataPreferences.DEFAULT_LYRICS_PROVIDER_ORDER) },
                    ) {
                        Text(
                            text = strings.lyricsProviderResetOrder,
                            color = accentColor,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(contentColor.copy(alpha = 0.10f))
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.Close,
                        contentDescription = strings.close,
                        tint = contentColor.copy(alpha = 0.85f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (lyricsState.isLoadingLyricsProviders || lyricsState.lyricsLoading) {
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(accentColor.copy(alpha = 0.10f))
                        .border(0.75.dp, accentColor.copy(alpha = 0.24f), cardShape)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        color = accentColor,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = if (lyricsState.lyricsProviders.isEmpty()) {
                            strings.lyricsProviderLoading
                        } else {
                            strings.lyricsProviderFetchingMore
                        },
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                        color = contentColor.copy(alpha = 0.90f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            val activeId = lyricsState.activeProvider?.providerId?.trim()?.lowercase()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(scrollState, enabled = !isDraggingProvider),
            ) {
                ReorderableColumn(
                    items = orderedIds,
                    itemKey = { it },
                    onReorderCommit = onReorderProviders,
                    itemSpacing = 8.dp,
                    handleSide = DragHandleSide.End,
                    handleZoneWidth = 64.dp,
                    onDraggingChanged = { isDraggingProvider = it },
                ) { index, providerId, isDragging ->
                    val provider = providersById[providerId]
                    val isSelected = provider != null && providerId == activeId
                    LyricsProviderPriorityRow(
                        rank = index + 1,
                        providerId = providerId,
                        provider = provider,
                        isSelected = isSelected,
                        isDragging = isDragging,
                        shape = cardShape,
                        contentColor = contentColor,
                        mutedColor = mutedColor,
                        accentColor = accentColor,
                        designTheme = designTheme,
                        onSelect = {
                            if (!isDraggingProvider && provider != null) {
                                onSelectProvider(provider.providerId)
                                onDismiss()
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun LyricsProviderPriorityRow(
    rank: Int,
    providerId: String,
    provider: LyricsProviderResult?,
    isSelected: Boolean,
    isDragging: Boolean,
    shape: RoundedCornerShape,
    contentColor: Color,
    mutedColor: Color,
    accentColor: Color,
    designTheme: DesignTheme,
    onSelect: () -> Unit,
) {
    val strings = LocalSonataStrings.current
    val available = provider != null && provider.lines.isNotEmpty()
    val displayName = provider?.providerName?.takeIf { it.isNotBlank() }
        ?: lyricsProviderDisplayName(providerId)

    val rowBg = when {
        isDragging && designTheme == DesignTheme.BASIC -> Color.White.copy(alpha = 0.18f)
        isDragging -> accentColor.copy(alpha = 0.22f)
        isSelected && designTheme == DesignTheme.BASIC -> Color.White.copy(alpha = 0.14f)
        isSelected -> accentColor.copy(alpha = 0.16f)
        !available -> contentColor.copy(alpha = 0.03f)
        designTheme == DesignTheme.MATERIAL_3 -> contentColor.copy(alpha = 0.05f)
        else -> Color.White.copy(alpha = 0.06f)
    }
    val rowBorder = when {
        isDragging && designTheme == DesignTheme.BASIC -> Color.White.copy(alpha = 0.65f)
        isDragging -> accentColor.copy(alpha = 0.80f)
        isSelected && designTheme == DesignTheme.BASIC -> Color.White.copy(alpha = 0.42f)
        isSelected -> accentColor.copy(alpha = 0.58f)
        else -> contentColor.copy(alpha = if (available) 0.12f else 0.06f)
    }

    Surface(
        onClick = onSelect,
        enabled = available,
        shape = shape,
        color = rowBg,
        border = BorderStroke(if (isSelected || isDragging) 1.dp else 0.75.dp, rowBorder),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(
                        if (rank == 1) accentColor.copy(alpha = 0.22f) else contentColor.copy(alpha = 0.08f),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = rank.toString(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = if (rank == 1) {
                        if (designTheme == DesignTheme.BASIC) Color.White else accentColor
                    } else {
                        mutedColor
                    },
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = 15.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                        ),
                        color = if (available) contentColor else mutedColor.copy(alpha = 0.65f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isSelected) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(accentColor.copy(alpha = 0.22f))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = strings.lyricsProviderActive,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = if (designTheme == DesignTheme.BASIC) Color.White else accentColor,
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (provider != null && provider.lines.isNotEmpty()) {
                    val syncBadgeLabel = when {
                        provider.isWordSynced -> strings.lyricsSyncWordSynced
                        provider.isSynced -> strings.lyricsSyncLineSynced
                        else -> strings.lyricsSyncPlain
                    }
                    val syncBadgeBg = when {
                        provider.isWordSynced -> accentColor.copy(alpha = 0.20f)
                        provider.isSynced -> contentColor.copy(alpha = 0.14f)
                        else -> contentColor.copy(alpha = 0.08f)
                    }
                    val syncBadgeFg = when {
                        provider.isWordSynced -> if (designTheme == DesignTheme.BASIC) Color.White else accentColor
                        provider.isSynced -> contentColor.copy(alpha = 0.90f)
                        else -> mutedColor
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(syncBadgeBg)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = syncBadgeLabel,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = syncBadgeFg,
                                maxLines = 1,
                            )
                        }
                        Text(
                            text = strings.lyricsProviderLineCount(provider.lines.size),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                            color = mutedColor,
                            maxLines = 1,
                        )
                    }
                } else {
                    Text(
                        text = strings.lyricsProviderUnavailableShort,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        color = mutedColor.copy(alpha = 0.62f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.DragHandle,
                    contentDescription = strings.reorderSongs,
                    tint = if (isDragging) accentColor else mutedColor,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
