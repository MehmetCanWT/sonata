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

import android.os.Build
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import dev.sonata.android.data.LyricsTranslator
import dev.sonata.android.ui.LYRIC_SYNC_LEAD_MS
import dev.sonata.android.ui.LyricsSkeleton
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SweptKaraokeLyricText
import dev.sonata.android.ui.i18n.LocalSonataStrings
import uniffi.sonata_android.AndroidLyricLine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

private const val INSTRUMENTAL_BREAK_MIN_GAP_MS = 5_000L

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
    val effectiveBlur = lyricsBlurEnabled && !reduceBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    var panelHeightPx by remember { mutableIntStateOf(0) }
    var isUserDragging by remember { mutableStateOf(false) }
    var autoFollow by remember(trackId) { mutableStateOf(true) }
    val strings = LocalSonataStrings.current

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
    var translatedLines by remember(trackId, translationLang) { mutableStateOf<List<String>?>(null) }
    var romanizedLines by remember(trackId) { mutableStateOf<List<String>?>(null) }

    LaunchedEffect(trackId, translationEnabled, translationLang, cleanedLines) {
        if (translationEnabled && cleanedLines.isNotEmpty() && translatedLines == null) {
            translatedLines = LyricsTranslator.translateLines(trackId, cleanedLines, translationLang)
        }
    }
    LaunchedEffect(trackId, romanizationEnabled, cleanedLines) {
        if (romanizationEnabled && cleanedLines.isNotEmpty() && romanizedLines == null) {
            romanizedLines = LyricsTranslator.romanizeLines(trackId, cleanedLines)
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
            var cand = lyrics.indexOfLast { (it.timeSecs * 1000.0).toLong() <= pos }.coerceAtLeast(0)
            // Keep an overlapping lead verse anchored while a nested (...) ad-lib starts mid-verse.
            while (cand > 0) {
                val candClean = cleanedLines[cand]
                val candIsBg = candClean.startsWith("(") && candClean.endsWith(")") && candClean.length > 2
                if (!candIsBg) break
                val prev = lyrics[cand - 1]
                val prevClean = cleanedLines[cand - 1]
                val prevIsBg = prevClean.startsWith("(") && prevClean.endsWith(")") && prevClean.length > 2
                if (prevIsBg) break
                val prevEndMs = prev.words
                    .maxOfOrNull { ((it.endSecs ?: (it.startSecs + 0.45)) * 1000.0).toLong() }
                    ?: ((prev.timeSecs * 1000.0).toLong() + 1_200L)
                if (pos < prevEndMs) {
                    cand -= 1
                } else {
                    break
                }
            }
            cand
        }
    }

    val introGapEndMs = remember(lyrics, isSyncedLyrics) {
        if (!isSyncedLyrics || lyrics.isEmpty()) {
            null
        } else {
            val firstStartMs = (lyrics[0].timeSecs * 1000.0).toLong()
            if (firstStartMs >= INSTRUMENTAL_BREAK_MIN_GAP_MS) firstStartMs else null
        }
    }
    val introItemOffset = if (introGapEndMs != null) 1 else 0

    val gapAfterIndices = remember(lyrics, cleanedLines, isSyncedLyrics) {
        if (!isSyncedLyrics || lyrics.size < 2) {
            emptyMap()
        } else {
            val gaps = HashMap<Int, Pair<Long, Long>>()
            var runningMaxEndMs = 0L
            for (i in 0 until lyrics.size - 1) {
                val cur = lyrics[i]
                val curStartMs = (cur.timeSecs * 1000.0).toLong()
                val curClean = cleanedLines[i]
                val curBg = curClean.startsWith("(") && curClean.endsWith(")") && curClean.length > 2
                val wordMax = cur.words.maxOfOrNull {
                    ((it.endSecs ?: (it.startSecs + 0.45)) * 1000.0).toLong()
                }
                val curEndMs = when {
                    wordMax != null && wordMax > curStartMs -> wordMax
                    curBg -> curStartMs + (curClean.length * 85L).coerceIn(1_400L, 3_600L)
                    else -> {
                        val nextNonBgStart = ((i + 1) until lyrics.size)
                            .firstOrNull { idx ->
                                val nc = cleanedLines[idx]
                                !(nc.startsWith("(") && nc.endsWith(")") && nc.length > 2)
                            }
                            ?.let { (lyrics[it].timeSecs * 1000.0).toLong() }
                        nextNonBgStart ?: (curStartMs + 3_000L)
                    }
                }
                runningMaxEndMs = maxOf(runningMaxEndMs, curEndMs)
                val nextStartMs = (lyrics[i + 1].timeSecs * 1000.0).toLong()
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
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    isUserDragging = false
                }
            }
        }
    }

    LaunchedEffect(
        activeIndex,
        lyrics.size,
        panelHeightPx,
        isSyncedLyrics,
        autoFollow,
        isUserDragging,
        introItemOffset,
    ) {
        if (!isSyncedLyrics ||
            !autoFollow ||
            isUserDragging ||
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

    val durationMs = clock.durationMs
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
                        val isBackground = cleanText.startsWith("(") && cleanText.endsWith(")") && cleanText.length > 2

                        val lineStartMs = (line.timeSecs * 1000.0).toLong()
                        val baseNextStartMs = ((index + 1) until lyrics.size)
                            .firstOrNull { nextIdx ->
                                if (isBackground) {
                                    true
                                } else {
                                    val nc = cleanedLines[nextIdx]
                                    !(nc.startsWith("(") && nc.endsWith(")") && nc.length > 2)
                                }
                            }
                            ?.let { (lyrics[it].timeSecs * 1000.0).toLong() }
                            ?: durationMs.takeIf { it > lineStartMs + 600L }
                            ?: (lineStartMs + 4_000L)
                        val wordMaxEndMs = remember(line.words) {
                            line.words
                                .maxOfOrNull { ((it.endSecs ?: (it.startSecs + 0.45)) * 1000.0).toLong() }
                        }
                        val nextStartMs = when {
                            isBackground -> {
                                val naturalEnd = lineStartMs + (cleanText.length * 85L).coerceIn(1_400L, 3_600L)
                                val computedEnd = maxOf(wordMaxEndMs ?: 0L, naturalEnd)
                                if (wordMaxEndMs == null && baseNextStartMs > lineStartMs + 250L) {
                                    minOf(computedEnd, baseNextStartMs)
                                } else {
                                    computedEnd
                                }
                            }
                            wordMaxEndMs != null && wordMaxEndMs > lineStartMs ->
                                maxOf(wordMaxEndMs, lineStartMs + 500L)
                            else -> baseNextStartMs
                        }

                        val isActive by remember(
                            index,
                            lineStartMs,
                            nextStartMs,
                            isBackground,
                            isCounter,
                            adjustedClockMs,
                            isSyncedLyrics,
                        ) {
                            derivedStateOf {
                                if (!isSyncedLyrics) {
                                    true
                                } else if (index == activeIndex) {
                                    true
                                } else {
                                    val pos = adjustedClockMs.value + LYRIC_SYNC_LEAD_MS
                                    val tailPadMs = if (isBackground) 480L else 280L
                                    val withinWindow = pos in lineStartMs..(nextStartMs + tailPadMs)
                                    if (!withinWindow) {
                                        false
                                    } else if (isBackground || isCounter || line.words.isNotEmpty()) {
                                        true
                                    } else {
                                        val currentActive = lyrics.getOrNull(activeIndex)
                                        val activeTrim = currentActive?.text?.trim().orEmpty()
                                        currentActive != null && (
                                            currentActive.isCounterVoice ||
                                                (activeTrim.startsWith("(") && activeTrim.endsWith(")"))
                                            )
                                    }
                                }
                            }
                        }

                        val interactionSource = remember { MutableInteractionSource() }
                        val isPressed by interactionSource.collectIsPressedAsState()

                        val liftTargetPx = with(density) { (if (isActive) (-2).dp else 0.dp).toPx() }
                        val liftPx by animateFloatAsState(
                            targetValue = liftTargetPx,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessLow,
                            ),
                            label = "lyricLift",
                        )
                        // Never scale above 1.0f so full-width lines never clip horizontally.
                        val rowScale by animateFloatAsState(
                            targetValue = when {
                                isPressed -> 0.96f
                                isActive -> 1.0f
                                else -> 0.94f
                            },
                            animationSpec = tween(360, easing = FastOutSlowInEasing),
                            label = "lyricScale",
                        )
                        val rowAlpha by animateFloatAsState(
                            targetValue = when {
                                isActive -> 1.0f
                                dist == 1 -> 0.62f
                                dist == 2 -> 0.42f
                                else -> 0.26f
                            },
                            animationSpec = tween(280),
                            label = "lyricAlpha",
                        )
                        val blurDp = if (effectiveBlur && !isActive && !isScrolling) {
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

            if (sourceLabel.isNotBlank()) {
                AnimatedVisibility(
                    visible = controlsVisible,
                    enter = fadeIn(tween(220)) + expandVertically(tween(220)),
                    exit = fadeOut(tween(260)) + shrinkVertically(tween(260)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp, bottom = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = strings.overhaulExtra.lyricsSourceLink(sourceLabel),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                textDecoration = TextDecoration.Underline,
                            ),
                            color = Color.White.copy(alpha = 0.62f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = if (onOpenSourceInfo != null) {
                                Modifier
                                    .clip(CircleShape)
                                    .clickable(onClick = onOpenSourceInfo)
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            } else {
                                Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            },
                        )
                    }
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
