/*
 * Lyric Share line-selection overlay and Video/Image Share modal sheet
 * with Gradient, Ambient, and Classic card styles plus Card (4:5) / Story (9:16) toggle.
 */
package dev.sonata.android.ui.lyrics

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import dev.sonata.android.DetailShareIcon
import dev.sonata.android.R
import dev.sonata.android.ui.HEADER_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.rememberArtworkPalette
import dev.sonata.android.ui.theme.LocalLunariaColors
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidTrack
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

const val LYRIC_SHARE_MAX_SELECTED_LINES = 6

/**
 * Full-panel overlay allowing users to tap and pick rounded lyric line cards
 * and confirm sharing via the floating frosted `[Cancel | Share]` action bar.
 */
@Composable
fun LyricShareSelectionOverlay(
    lines: List<LyricShareLineItem>,
    initialSelectedIndex: Int?,
    fontFamily: FontFamily = FontFamily.Default,
    onCancel: () -> Unit,
    onShareSelected: (List<LyricShareLineItem>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val strings = LocalSonataStrings.current

    var selectedIndices by remember(lines, initialSelectedIndex) {
        val initial = initialSelectedIndex
            ?.let { idx -> lines.firstOrNull { it.index == idx }?.index ?: lines.getOrNull(idx)?.index }
        mutableStateOf(if (initial != null) setOf(initial) else emptySet())
    }
    val listState = rememberLazyListState()

    LaunchedEffect(lines, initialSelectedIndex) {
        val pos = initialSelectedIndex?.let { idx ->
            lines.indexOfFirst { it.index == idx }.takeIf { it >= 0 }
                ?: idx.takeIf { it in lines.indices }
        }
        if (pos != null) {
            listState.scrollToItem((pos - 1).coerceAtLeast(0))
        }
    }

    BackHandler(onBack = onCancel)

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Selection counter / instruction header pill
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                val hintText = if (selectedIndices.isEmpty()) {
                    strings.lyricShare.selectLinesHint(LYRIC_SHARE_MAX_SELECTED_LINES)
                } else {
                    strings.lyricShare.selectedLinesCount(selectedIndices.size, LYRIC_SHARE_MAX_SELECTED_LINES)
                }
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.13f))
                        .border(0.75.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = hintText,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = Color.White.copy(alpha = 0.92f),
                    )
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 6.dp,
                    bottom = 104.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                itemsIndexed(
                    items = lines,
                    key = { _, item -> item.index },
                    contentType = { _, _ -> "lyric_share_line" },
                ) { _, item ->
                    val isSelected = item.index in selectedIndices
                    LyricShareSelectableLineCard(
                        text = item.text,
                        selected = isSelected,
                        fontFamily = fontFamily,
                        onClick = {
                            if (isSelected) {
                                selectedIndices = selectedIndices - item.index
                            } else if (selectedIndices.size >= LYRIC_SHARE_MAX_SELECTED_LINES) {
                                Toast.makeText(
                                    context,
                                    strings.lyricShare.maxLinesLimitReached(LYRIC_SHARE_MAX_SELECTED_LINES),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                selectedIndices = selectedIndices + item.index
                            }
                        },
                    )
                }
            }
        }

        LyricShareFloatingActionBar(
            selectedCount = selectedIndices.size,
            onCancel = onCancel,
            onShare = {
                val chosen = lines.filter { it.index in selectedIndices }
                if (chosen.isNotEmpty()) {
                    onShareSelected(chosen)
                }
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 20.dp, vertical = 14.dp),
        )
    }
}

/**
 * Rounded selectable lyric line card used in Lyric Share selection mode.
 */
@Composable
fun LyricShareSelectableLineCard(
    text: String,
    selected: Boolean,
    fontFamily: FontFamily = FontFamily.Default,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgColor by animateColorAsState(
        targetValue = if (selected) Color.White.copy(alpha = 0.20f) else Color.White.copy(alpha = 0.08f),
        animationSpec = tween(180),
        label = "lyricCardBg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) Color.White.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.14f),
        animationSpec = tween(180),
        label = "lyricCardBorder",
    )
    val shape = RoundedCornerShape(16.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bgColor, shape)
            .border(if (selected) 1.35.dp else 0.75.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium.copy(
                fontFamily = fontFamily,
                fontSize = 18.sp,
                lineHeight = 24.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
            ),
            color = if (selected) Color.White else Color.White.copy(alpha = 0.78f),
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(if (selected) Color.White else Color.Transparent)
                .border(
                    width = 1.4.dp,
                    color = if (selected) Color.White else Color.White.copy(alpha = 0.36f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    imageVector = SonataIcons.Check,
                    contentDescription = null,
                    tint = Color(0xFF121216),
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

/**
 * Floating frosted bottom pill bar `[✕ Cancel | 📤 Share]` shown during Lyric Share selection.
 */
@Composable
fun LyricShareFloatingActionBar(
    selectedCount: Int,
    onCancel: () -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalSonataStrings.current
    val shareEnabled = selectedCount > 0
    val barShape = RoundedCornerShape(percent = 50)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 420.dp)
            .clip(barShape)
            .background(Color(0xFF1A1B20).copy(alpha = 0.86f), barShape)
            .border(0.9.dp, Color.White.copy(alpha = 0.20f), barShape)
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Translucent Cancel pill
        Row(
            modifier = Modifier
                .weight(1f)
                .height(46.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.12f))
                .border(0.75.dp, Color.White.copy(alpha = 0.16f), CircleShape)
                .clickable(onClick = onCancel),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = SonataIcons.Close,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(7.dp))
            Text(
                text = strings.cancel,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // High-contrast white primary Share pill
        Row(
            modifier = Modifier
                .weight(1f)
                .height(46.dp)
                .clip(CircleShape)
                .background(if (shareEnabled) Color.White else Color.White.copy(alpha = 0.28f))
                .clickable(enabled = shareEnabled, onClick = onShare),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = DetailShareIcon,
                contentDescription = null,
                tint = if (shareEnabled) Color(0xFF111115) else Color.White.copy(alpha = 0.55f),
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(7.dp))
            Text(
                text = strings.share,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                ),
                color = if (shareEnabled) Color(0xFF111115) else Color.White.copy(alpha = 0.55f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Modal bottom sheet presenting a live animated or static preview of the selected
 * lyrics card with format, style, aspect-ratio, logo toggle, Save, and Share actions.
 */
@Composable
fun LyricShareSheet(
    track: AndroidTrack?,
    selectedLines: List<LyricShareLineItem>,
    fontFamily: FontFamily = FontFamily.Default,
    customTypeface: Typeface? = null,
    onDismiss: () -> Unit,
    onStatusMessage: (String) -> Unit = {},
) {
    if (track == null || selectedLines.isEmpty()) return

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val theme = LocalLunariaColors.current
    val strings = LocalSonataStrings.current

    val highResUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(HEADER_ART_PX) }
    val artPalette = rememberArtworkPalette(highResUrl, dark = true, artPx = HEADER_ART_PX, animated = false)
    val cardPalette = remember(artPalette) { buildLyricShareCardPalette(artPalette) }
    val timeline = remember(selectedLines) { buildLyricVideoTimeline(selectedLines) }

    var loadedBitmap by remember(highResUrl) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(highResUrl) {
        loadedBitmap = null
        if (highResUrl.isNullOrBlank()) return@LaunchedEffect
        val req = ImageRequest.Builder(context)
            .data(highResUrl)
            .size(720)
            .precision(Precision.INEXACT)
            .allowHardware(false)
            .build()
        val result = SingletonImageLoader.get(context).execute(req)
        val bmp = (result as? SuccessResult)?.image?.toBitmap()
        if (bmp != null) {
            loadedBitmap = bmp.copy(Bitmap.Config.ARGB_8888, false) ?: bmp
        }
    }

    var selectedFormat by remember { mutableStateOf(LyricShareFormat.VIDEO) }
    var selectedStyle by remember { mutableStateOf(LyricShareStyle.GRADIENT) }
    var isStoryFormat by remember { mutableStateOf(false) }
    var showSonataLogo by remember { mutableStateOf(true) }
    var busyAction by remember { mutableStateOf<String?>(null) }
    var exportProgress by remember { mutableFloatStateOf(0f) }

    // Continuous preview clock for Video mode; reads stay deferred in draw/graphicsLayer phases.
    val previewTimeMs = remember { mutableLongStateOf(0L) }
    LaunchedEffect(selectedFormat, timeline) {
        if (selectedFormat != LyricShareFormat.VIDEO) {
            previewTimeMs.longValue = 0L
            return@LaunchedEffect
        }
        val startNanos = withFrameNanos { it }
        while (true) {
            withFrameNanos { nowNanos ->
                val elapsedMs = ((nowNanos - startNanos) / 1_000_000L).coerceAtLeast(0L)
                previewTimeMs.longValue = elapsedMs % timeline.totalDurationMs.coerceAtLeast(1L)
            }
        }
    }

    val sheetSurfaceColor = remember(theme) {
        lerpCardColor(theme.eclipseSurface, Color(0xFF17171D), if (theme.isDark) 0.52f else 0.88f)
            .copy(alpha = 0.96f)
    }

    Dialog(
        onDismissRequest = { if (busyAction == null) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0A0E).copy(alpha = 0.68f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { if (busyAction == null) onDismiss() },
                )
                .statusBarsPadding(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
            Column(
                modifier = Modifier
                    .widthIn(max = 500.dp)
                    .fillMaxWidth()
                    .clip(sheetShape)
                    .background(sheetSurfaceColor, sheetShape)
                    .border(0.9.dp, Color.White.copy(alpha = 0.16f), sheetShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Drag handle
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(4.5.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.34f))
                        .clickable(enabled = busyAction == null, onClick = onDismiss),
                )

                Spacer(Modifier.height(14.dp))

                // Title & subtitle
                Text(
                    text = strings.lyricShare.shareLyricsTitle,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = strings.lyricShare.shareLyricsSubtitle,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    ),
                    color = Color.White.copy(alpha = 0.68f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )

                Spacer(Modifier.height(14.dp))

                // Dual segmented pill rows: Format [ Video | Image ] and Style [ Gradient | Ambient | Classic ]
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    FrostedSegmentedPillRow(
                        options = listOf(
                            LyricShareFormat.VIDEO to strings.lyricShare.formatVideo,
                            LyricShareFormat.IMAGE to strings.lyricShare.formatImage,
                        ),
                        selected = selectedFormat,
                        enabled = busyAction == null,
                        onSelect = { selectedFormat = it },
                        modifier = Modifier.fillMaxWidth(0.74f),
                    )
                    FrostedSegmentedPillRow(
                        options = listOf(
                            LyricShareStyle.GRADIENT to strings.lyricShare.styleGradient,
                            LyricShareStyle.AMBIENT to strings.lyricShare.styleAmbient,
                            LyricShareStyle.CLASSIC to strings.lyricShare.styleClassic,
                        ),
                        selected = selectedStyle,
                        enabled = busyAction == null,
                        onSelect = { selectedStyle = it },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(Modifier.height(16.dp))

                // Live centered preview card
                val targetAspect = if (isStoryFormat) 9f / 16f else 4f / 5f
                val animatedAspect by animateFloatAsState(
                    targetValue = targetAspect,
                    animationSpec = tween(260, easing = FastOutSlowInEasing),
                    label = "previewAspect",
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(276.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LyricSharePreviewCard(
                        trackTitle = track.title,
                        artistName = track.artist,
                        artwork = loadedBitmap,
                        lines = selectedLines,
                        style = selectedStyle,
                        isStoryFormat = isStoryFormat,
                        isVideoMode = selectedFormat == LyricShareFormat.VIDEO,
                        showSonataLogo = showSonataLogo,
                        palette = cardPalette,
                        timeline = timeline,
                        timeMsProvider = { previewTimeMs.longValue },
                        fontFamily = fontFamily,
                        modifier = Modifier
                            .height(272.dp)
                            .aspectRatio(animatedAspect, matchHeightConstraintsFirst = true),
                    )
                }

                Spacer(Modifier.height(16.dp))

                // Full-width aspect switch pill: [Switch to Card] <-> [Switch to Story]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.10f))
                        .border(0.8.dp, Color.White.copy(alpha = 0.18f), CircleShape)
                        .clickable(enabled = busyAction == null) { isStoryFormat = !isStoryFormat }
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (isStoryFormat) SonataIcons.Image else StoryFrameIcon,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (isStoryFormat) {
                            strings.lyricShare.switchToCard
                        } else {
                            strings.lyricShare.switchToStory
                        },
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.height(10.dp))

                // "Show Sonata logo" toggle row pill
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(0.75.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                        .clickable(enabled = busyAction == null) { showSonataLogo = !showSonataLogo }
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_sonata_moon),
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = strings.lyricShare.showSonataLogo,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = Color.White,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Switch(
                        checked = showSonataLogo,
                        onCheckedChange = { if (busyAction == null) showSonataLogo = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF141418),
                            checkedTrackColor = Color.White,
                            uncheckedThumbColor = Color.White.copy(alpha = 0.80f),
                            uncheckedTrackColor = Color.White.copy(alpha = 0.18f),
                            uncheckedBorderColor = Color.White.copy(alpha = 0.25f),
                        ),
                    )
                }

                if (busyAction != null && selectedFormat == LyricShareFormat.VIDEO) {
                    Spacer(Modifier.height(10.dp))
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        LinearProgressIndicator(
                            progress = { exportProgress.coerceIn(0f, 1f) },
                            color = Color.White,
                            trackColor = Color.White.copy(alpha = 0.16f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(CircleShape),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = strings.lyricShare.renderingVideo,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.72f),
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                // Bottom equal pill buttons: [⬇️ Save] and white [📤 Share]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Translucent Save pill
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.13f))
                            .border(0.85.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                            .clickable(enabled = busyAction == null) {
                                busyAction = "save"
                                exportProgress = 0f
                                val req = LyricShareRenderRequest(
                                    trackTitle = track.title,
                                    artistName = track.artist,
                                    artwork = loadedBitmap,
                                    lines = selectedLines,
                                    style = selectedStyle,
                                    isStoryFormat = isStoryFormat,
                                    showSonataLogo = showSonataLogo,
                                    palette = cardPalette,
                                    customTypeface = customTypeface,
                                )
                                scope.launch {
                                    val savedOk = if (selectedFormat == LyricShareFormat.VIDEO) {
                                        LyricVideoExporter.saveMp4ToGallery(context, req) { exportProgress = it }
                                    } else {
                                        LyricVideoExporter.savePngToGallery(context, req)
                                    }
                                    busyAction = null
                                    val msg = when {
                                        savedOk && selectedFormat == LyricShareFormat.VIDEO ->
                                            strings.lyricShare.savedVideoToGallery
                                        savedOk -> strings.savedImageToGallery
                                        selectedFormat == LyricShareFormat.VIDEO ->
                                            strings.lyricShare.failedToSaveVideo
                                        else -> strings.failedToSaveImage
                                    }
                                    onStatusMessage(msg)
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (busyAction == "save") {
                            CircularProgressIndicator(
                                color = Color.White,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(17.dp),
                            )
                        } else {
                            Icon(
                                imageVector = SonataIcons.Download,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = strings.save,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    // High-contrast white Share pill
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                            .clickable(enabled = busyAction == null) {
                                busyAction = "share"
                                exportProgress = 0f
                                val req = LyricShareRenderRequest(
                                    trackTitle = track.title,
                                    artistName = track.artist,
                                    artwork = loadedBitmap,
                                    lines = selectedLines,
                                    style = selectedStyle,
                                    isStoryFormat = isStoryFormat,
                                    showSonataLogo = showSonataLogo,
                                    palette = cardPalette,
                                    customTypeface = customTypeface,
                                )
                                scope.launch {
                                    val isVideo = selectedFormat == LyricShareFormat.VIDEO
                                    val uri = if (isVideo) {
                                        LyricVideoExporter.exportMp4ToCache(context, req) { exportProgress = it }
                                    } else {
                                        LyricVideoExporter.exportPngToCache(context, req)
                                    }
                                    busyAction = null
                                    if (uri != null) {
                                        val send = Intent(Intent.ACTION_SEND).apply {
                                            type = if (isVideo) "video/mp4" else "image/png"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            putExtra(Intent.EXTRA_SUBJECT, track.title)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        dev.sonata.android.data.runCatchingUnit {
                                            context.startActivity(Intent.createChooser(send, strings.share))
                                        }
                                    } else {
                                        val failMsg = if (isVideo) {
                                            strings.lyricShare.failedToSaveVideo
                                        } else {
                                            strings.failedToSaveImage
                                        }
                                        onStatusMessage(failMsg)
                                        Toast.makeText(context, failMsg, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (busyAction == "share") {
                            CircularProgressIndicator(
                                color = Color(0xFF111115),
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(17.dp),
                            )
                        } else {
                            Icon(
                                imageVector = DetailShareIcon,
                                contentDescription = null,
                                tint = Color(0xFF111115),
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = strings.share,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = Color(0xFF111115),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> FrostedSegmentedPillRow(
    options: List<Pair<T, String>>,
    selected: T,
    enabled: Boolean,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val trackShape = CircleShape
    Row(
        modifier = modifier
            .clip(trackShape)
            .background(Color.White.copy(alpha = 0.08f), trackShape)
            .border(0.75.dp, Color.White.copy(alpha = 0.14f), trackShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            val pillColor by animateColorAsState(
                targetValue = if (isSelected) Color.White.copy(alpha = 0.22f) else Color.Transparent,
                animationSpec = tween(160),
                label = "segPillBg",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(34.dp)
                    .clip(CircleShape)
                    .background(pillColor)
                    .then(
                        if (isSelected) {
                            Modifier.border(0.75.dp, Color.White.copy(alpha = 0.28f), CircleShape)
                        } else {
                            Modifier
                        },
                    )
                    .clickable(enabled = enabled) { onSelect(value) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 12.5.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                    ),
                    color = if (isSelected) Color.White else Color.White.copy(alpha = 0.68f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun LyricSharePreviewCard(
    trackTitle: String,
    artistName: String,
    artwork: Bitmap?,
    lines: List<LyricShareLineItem>,
    style: LyricShareStyle,
    isStoryFormat: Boolean,
    isVideoMode: Boolean,
    showSonataLogo: Boolean,
    palette: LyricShareCardPalette,
    timeline: LyricVideoTimeline,
    timeMsProvider: () -> Long,
    fontFamily: FontFamily,
    modifier: Modifier = Modifier,
) {
    val cardShape = RoundedCornerShape(18.dp)
    val baseGradientBrush = remember(style, palette) {
        when (style) {
            LyricShareStyle.GRADIENT -> Brush.verticalGradient(
                listOf(palette.gradientTop, palette.gradientMid, palette.gradientBottom),
            )
            LyricShareStyle.AMBIENT -> Brush.verticalGradient(
                listOf(palette.ambientBgBase, palette.ambientBgBase),
            )
            LyricShareStyle.CLASSIC -> Brush.linearGradient(
                listOf(palette.classicAccentSheen, palette.classicCardBg),
            )
        }
    }

    Box(
        modifier = modifier
            .shadow(
                elevation = 18.dp,
                shape = cardShape,
                clip = false,
                ambientColor = palette.glowPrimary,
                spotColor = palette.glowPrimary,
            )
            .clip(cardShape)
            .background(baseGradientBrush)
            .drawBehind {
                val w = size.width
                val h = size.height
                val phase = if (isVideoMode && timeline.totalDurationMs > 0L) {
                    val t = timeMsProvider() % timeline.totalDurationMs.coerceAtLeast(1L)
                    (t.toFloat() / timeline.totalDurationMs.toFloat()) * (2f * PI.toFloat())
                } else {
                    0f
                }
                when (style) {
                    LyricShareStyle.GRADIENT -> {
                        val dx = sin(phase) * w * 0.045f
                        val dy = cos(phase) * h * 0.030f
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    palette.glowPrimary.copy(alpha = 0.52f),
                                    palette.glowPrimary.copy(alpha = 0f),
                                ),
                                center = Offset(w * 0.50f + dx, h * 0.34f + dy),
                                radius = w * 0.72f,
                            ),
                            radius = w * 0.72f,
                            center = Offset(w * 0.50f + dx, h * 0.34f + dy),
                        )
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    palette.glowSecondary.copy(alpha = 0.34f),
                                    palette.glowSecondary.copy(alpha = 0f),
                                ),
                                center = Offset(w * 0.82f - dx * 0.8f, h * 0.78f - dy * 0.7f),
                                radius = w * 0.56f,
                            ),
                            radius = w * 0.56f,
                            center = Offset(w * 0.82f - dx * 0.8f, h * 0.78f - dy * 0.7f),
                        )
                    }
                    LyricShareStyle.AMBIENT -> {
                        val dx = sin(phase) * w * 0.06f
                        val dy = cos(phase) * h * 0.04f
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    palette.ambientBlobA.copy(alpha = 0.68f),
                                    palette.ambientBlobA.copy(alpha = 0f),
                                ),
                                center = Offset(w * 0.24f + dx, h * 0.24f + dy),
                                radius = w * 0.85f,
                            ),
                            radius = w * 0.85f,
                            center = Offset(w * 0.24f + dx, h * 0.24f + dy),
                        )
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    palette.ambientBlobB.copy(alpha = 0.58f),
                                    palette.ambientBlobB.copy(alpha = 0f),
                                ),
                                center = Offset(w * 0.80f - dx, h * 0.64f - dy),
                                radius = w * 0.80f,
                            ),
                            radius = w * 0.80f,
                            center = Offset(w * 0.80f - dx, h * 0.64f - dy),
                        )
                        drawRect(Color.Black.copy(alpha = 0.24f))
                    }
                    LyricShareStyle.CLASSIC -> {
                        if (isVideoMode) {
                            val dx = sin(phase) * w * 0.05f
                            drawCircle(
                                brush = Brush.radialGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = 0.08f),
                                        Color.Transparent,
                                    ),
                                    center = Offset(w * 0.50f + dx, h * 0.42f),
                                    radius = w * 0.78f,
                                ),
                                radius = w * 0.78f,
                                center = Offset(w * 0.50f + dx, h * 0.42f),
                            )
                        }
                    }
                }
            }
            .border(0.9.dp, palette.strokeColor, cardShape),
    ) {
        val horizontalPad = if (isStoryFormat) 14.dp else 16.dp
        val verticalPad = if (isStoryFormat) 16.dp else 14.dp
        val totalChars = remember(lines) { lines.sumOf { it.text.length } }
        val baseFontSize = when {
            lines.size <= 2 -> if (isStoryFormat) 13.5f else 14.5f
            lines.size <= 4 -> if (isStoryFormat) 11.5f else 12f
            else -> if (isStoryFormat) 9.8f else 10.2f
        }
        val charFactor = when {
            totalChars > 260 -> 0.72f
            totalChars > 180 -> 0.84f
            else -> 1f
        }
        val fontSize = (baseFontSize * charFactor).sp
        val lineHeight = fontSize * 1.24f

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = horizontalPad, vertical = verticalPad),
        ) {
            if (style == LyricShareStyle.AMBIENT) {
                Text(
                    text = "“",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontFamily = fontFamily,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = Color.White.copy(alpha = 0.34f),
                )
            }

            // Lyrics block centered vertically in available preview space
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.CenterStart,
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(if (lines.size >= 5) 4.dp else 6.dp),
                ) {
                    lines.forEachIndexed { idx, line ->
                        val inactiveAlpha = when (style) {
                            LyricShareStyle.GRADIENT -> 0.42f
                            LyricShareStyle.AMBIENT -> 0.38f
                            LyricShareStyle.CLASSIC -> 0.48f
                        }
                        Text(
                            text = line.text,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = fontFamily,
                                fontSize = fontSize,
                                lineHeight = lineHeight,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = Color.White,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.graphicsLayer {
                                if (!isVideoMode) {
                                    alpha = 0.97f
                                    scaleX = 1f
                                    scaleY = 1f
                                } else {
                                    val emphasis = computeLineEmphasis(idx, timeMsProvider(), timeline)
                                    alpha = inactiveAlpha + (1f - inactiveAlpha) * emphasis
                                    val s = 0.985f + 0.025f * emphasis
                                    scaleX = s
                                    scaleY = s
                                    transformOrigin = TransformOrigin(0f, 0.5f)
                                }
                            },
                        )
                    }
                }
            }

            if (style != LyricShareStyle.CLASSIC) {
                HorizontalDivider(
                    color = Color.White.copy(alpha = 0.14f),
                    thickness = 0.6.dp,
                    modifier = Modifier.padding(bottom = 7.dp),
                )
            } else {
                Spacer(Modifier.height(6.dp))
            }

            // Bottom track cover + title + artist badge + optional Sonata watermark
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                val thumbShape = RoundedCornerShape(5.dp)
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(thumbShape)
                        .background(Color.White.copy(alpha = 0.16f))
                        .border(0.5.dp, Color.White.copy(alpha = 0.28f), thumbShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (artwork != null) {
                        Image(
                            bitmap = artwork.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = SonataIcons.MusicNote,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.72f),
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = trackTitle,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 8.5.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (artistName.isNotBlank()) {
                        Text(
                            text = artistName,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 7.5.sp,
                                fontWeight = FontWeight.Normal,
                            ),
                            color = Color.White.copy(alpha = 0.76f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (showSonataLogo) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_sonata_moon),
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.78f),
                            modifier = Modifier.size(8.5.dp),
                        )
                        Text(
                            text = "Sonata",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 8.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.2.sp,
                            ),
                            color = Color.White.copy(alpha = 0.78f),
                        )
                    }
                }
            }
        }
    }
}

private val StoryFrameIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "SonataStoryFrame",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = SolidColor(Color.Transparent),
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(7.5f, 3f)
            lineTo(16.5f, 3f)
            arcToRelative(2.2f, 2.2f, 0f, false, true, 2.2f, 2.2f)
            lineTo(18.7f, 18.8f)
            arcToRelative(2.2f, 2.2f, 0f, false, true, -2.2f, 2.2f)
            lineTo(7.5f, 21f)
            arcToRelative(2.2f, 2.2f, 0f, false, true, -2.2f, -2.2f)
            lineTo(5.3f, 5.2f)
            arcToRelative(2.2f, 2.2f, 0f, false, true, 2.2f, -2.2f)
            close()
            moveTo(9f, 7f)
            lineTo(15f, 7f)
            moveTo(9f, 17f)
            lineTo(15f, 17f)
        }
    }.build()
}
