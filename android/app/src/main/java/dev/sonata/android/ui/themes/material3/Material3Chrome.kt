/*
 * Material 3 Expressive shared chrome, floating tonal navigation bar, mini-player,
 * wavy playback progress scrubber, and expressive row primitives.
 */
package dev.sonata.android.ui.themes.material3

import android.content.Intent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.AndroidTab
import dev.sonata.android.AvatarCircleContent
import dev.sonata.android.DetailShareIcon
import dev.sonata.android.LocalLiquidGlassEnabled
import dev.sonata.android.LocalReduceAnimation
import dev.sonata.android.LocalReduceDynamicBlur
import dev.sonata.android.ui.theme.SonataRadioWavesIcon
import dev.sonata.android.adaptiveLiquidGlass
import dev.sonata.android.buildShareUrlForCollection
import dev.sonata.android.isGlassSupported
import dev.sonata.android.ui.LocalSearchFieldOnSurface
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SearchField
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataThemeHeaderLogo
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.localizeMoodTitle
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.viewmodel.AppNavigationUiState
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidTrack
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

internal val M3CardShape = RoundedCornerShape(22.dp)
internal val M3HeroShape = RoundedCornerShape(28.dp)
internal val M3MiniPlayerShape = RoundedCornerShape(24.dp)
internal val M3NavBarShape = RoundedCornerShape(30.dp)
internal val M3SearchBarShape = RoundedCornerShape(28.dp)
internal val M3TrackArtShape = RoundedCornerShape(14.dp)

@Composable
internal fun Material3TopChrome(
    navigationState: AppNavigationUiState,
    collectionBrowseId: String?,
    collectionTitle: String?,
    moodCategoryTitle: String?,
    query: String,
    signedIn: Boolean,
    accountProfile: AndroidAccountProfile?,
    showAllMoods: Boolean,
    showListeningHistory: Boolean,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: () -> Unit,
    onShareCollectionClick: (() -> Unit)?,
    onHistoryClick: () -> Unit,
    onAvatarClick: () -> Unit,
    modifier: Modifier = Modifier,
    scrollCollapseProvider: () -> Float = { 0f },
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val safeTop = rememberSafeTopInset() + 6.dp
    val showBack = collectionTitle != null || moodCategoryTitle != null || showAllMoods || showListeningHistory
    val showSearch = navigationState.activeTab == AndroidTab.Search && !showBack
    val collapsible = !showBack && !showSearch
    val isInteractive by remember(collapsible, scrollCollapseProvider) {
        derivedStateOf { !collapsible || scrollCollapseProvider() < 0.65f }
    }
    val collapseShiftPx = with(LocalDensity.current) { 58.dp.toPx() }
    val collapseModifier = if (collapsible) {
        Modifier.graphicsLayer {
            val p = scrollCollapseProvider().coerceIn(0f, 1f)
            alpha = (1f - p * 1.15f).coerceIn(0f, 1f)
            translationY = -collapseShiftPx * p
        }
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(collapseModifier)
            .padding(top = safeTop)
            .height(54.dp)
            .padding(horizontal = PAGE_GUTTER),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showBack) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .adaptiveLiquidGlass(
                        shape = CircleShape,
                        fallbackColor = scheme.surfaceContainerHigh,
                    )
                    .clip(CircleShape)
                    .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.35f), CircleShape)
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onBack()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.ChevronLeft,
                    contentDescription = strings.back,
                    tint = scheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        if (showSearch) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .adaptiveLiquidGlass(
                        shape = M3SearchBarShape,
                        fallbackColor = scheme.surfaceContainerHigh,
                    )
                    .clip(M3SearchBarShape),
                contentAlignment = Alignment.CenterStart,
            ) {
                CompositionLocalProvider(LocalSearchFieldOnSurface provides true) {
                    SearchField(
                        query = query,
                        onQueryChange = onQueryChange,
                        onSubmit = onSearchSubmit,
                        placeholder = strings.searchPlaceholder,
                    )
                }
            }
        } else {
            val heading = when {
                collectionTitle != null -> ""
                moodCategoryTitle != null -> localizeMoodTitle(moodCategoryTitle, strings)
                showAllMoods -> strings.allMoodsAndGenres
                showListeningHistory -> strings.listeningHistory
                else -> null
            }
            if (heading != null) {
                Text(
                    text = heading,
                    style = MaterialTheme.typography.titleLarge,
                    color = scheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else {
                SonataThemeHeaderLogo(size = 32.dp)
                Spacer(Modifier.weight(1f))
            }
        }

        if (collectionTitle != null && showBack) {
            val shareChooserTitle = strings.share
            val onShareClick = {
                if (onShareCollectionClick != null) {
                    onShareCollectionClick()
                } else {
                    val id = collectionBrowseId.orEmpty()
                    val url = buildShareUrlForCollection(id, collectionTitle)
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, collectionTitle)
                        putExtra(Intent.EXTRA_TEXT, url)
                    }
                    context.startActivity(Intent.createChooser(sendIntent, shareChooserTitle))
                }
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = scheme.surfaceContainerHigh)
                    .clip(CircleShape)
                    .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.35f), CircleShape)
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onShareClick()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DetailShareIcon,
                    contentDescription = strings.share,
                    tint = scheme.onSurface,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else if (!showListeningHistory) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = scheme.surfaceContainerHigh)
                    .clip(CircleShape)
                    .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.35f), CircleShape)
                    .clickable(enabled = isInteractive) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onHistoryClick()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.History,
                    contentDescription = strings.listeningHistory,
                    tint = scheme.onSurface,
                    modifier = Modifier.size(19.dp),
                )
            }
        }

        AvatarCircleContent(
            profile = accountProfile,
            signedIn = signedIn,
            size = 42.dp,
            enabled = isInteractive,
            onClick = onAvatarClick,
        )
    }
}

@Composable
internal fun Material3BottomChrome(
    selectedTab: AndroidTab,
    onTabSelected: (AndroidTab) -> Unit,
    activeTrack: AndroidTrack?,
    isPlaying: Boolean,
    isBuffering: Boolean,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onExpand: () -> Unit,
    personalOnlyMode: Boolean,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
    val tabs = remember(personalOnlyMode, strings) {
        buildList {
            add(Triple(AndroidTab.Home, strings.tabHome, SonataIcons.Home))
            if (!personalOnlyMode) {
                add(Triple(AndroidTab.Explore, strings.tabExplore, SonataIcons.TabExplore))
            }
            add(Triple(AndroidTab.Radio, strings.tabRadio, SonataRadioWavesIcon))
            add(Triple(AndroidTab.Library, strings.tabLibrary, SonataIcons.TabLibrary))
            add(Triple(AndroidTab.Search, strings.tabSearch, SonataIcons.TabSearch))
        }
    }
    val effectiveTab = selectedTab

    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (activeTrack != null) {
            Material3MiniPlayer(
                track = activeTrack,
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                onPlayPause = onPlayPause,
                onNext = onNext,
                onPrevious = onPrevious,
                onExpand = onExpand,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (glassOn) {
                        Modifier.adaptiveLiquidGlass(
                            shape = M3NavBarShape,
                            fallbackColor = scheme.surfaceContainerHigh,
                        )
                    } else {
                        Modifier
                            .clip(M3NavBarShape)
                            .background(scheme.surfaceContainerHigh.copy(alpha = 0.92f))
                            .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.45f), M3NavBarShape)
                    },
                )
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { (tab, label, icon) ->
                val selected = tab == effectiveTab
                val itemTint by animateColorAsState(
                    targetValue = if (selected) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.36f),
                    animationSpec = tween(180),
                    label = "m3NavItemTint",
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(20.dp))
                        .clickable { onTabSelected(tab) }
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        tint = itemTint,
                        modifier = Modifier
                            .size(22.dp)
                            .graphicsLayer {
                                val s = if (selected) 1.08f else 1f
                                scaleX = s
                                scaleY = s
                            },
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 11.sp,
                        ),
                        color = itemTint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun Material3MiniPlayer(
    track: AndroidTrack,
    isPlaying: Boolean,
    isBuffering: Boolean,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current
    val artUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(ROW_ART_PX) }
    val artReq = rememberArtworkRequest(artUrl, 160, 160)
    var horizDrag by remember { mutableFloatStateOf(0f) }
    var vertDrag by remember { mutableFloatStateOf(0f) }

    Box(
        modifier = modifier
            .height(64.dp)
            .adaptiveLiquidGlass(
                shape = M3MiniPlayerShape,
                fallbackColor = scheme.surfaceContainerHigh.copy(alpha = 0.96f),
            )
            .clip(M3MiniPlayerShape)
            .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.36f), M3MiniPlayerShape)
            .clickable(onClick = onExpand)
            .pointerInput(track.id) {
                detectHorizontalDragGestures(
                    onHorizontalDrag = { change, amount ->
                        change.consume()
                        horizDrag += amount
                    },
                    onDragEnd = {
                        when {
                            horizDrag < -90f -> onNext()
                            horizDrag > 90f -> onPrevious()
                        }
                        horizDrag = 0f
                    },
                    onDragCancel = { horizDrag = 0f },
                )
            }
            .pointerInput(track.id) {
                detectVerticalDragGestures(
                    onVerticalDrag = { change, amount ->
                        change.consume()
                        vertDrag += amount
                    },
                    onDragEnd = {
                        if (vertDrag < -75f) onExpand()
                        vertDrag = 0f
                    },
                    onDragCancel = { vertDrag = 0f },
                )
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(M3TrackArtShape)
                    .background(scheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                if (artReq != null) {
                    AsyncImage(
                        model = artReq,
                        contentDescription = track.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = SonataIcons.MusicNote,
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Expressive squircle Play/Pause button
            val playCorner by animateDpAsState(
                targetValue = if (isPlaying) 14.dp else 22.dp,
                animationSpec = tween(220),
                label = "m3MiniPlayCorner",
            )
            val playShape = RoundedCornerShape(playCorner)
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(playShape)
                    .background(scheme.primaryContainer)
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onPlayPause()
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (isBuffering) {
                    CircularProgressIndicator(
                        color = scheme.onPrimaryContainer,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Icon(
                        imageVector = if (isPlaying) SonataIcons.Pause else SonataIcons.Play,
                        contentDescription = if (isPlaying) strings.pause else strings.play,
                        tint = scheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            IconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onNext()
                },
                modifier = Modifier.size(44.dp),
            ) {
                Icon(
                    imageVector = SonataIcons.SkipNext,
                    contentDescription = strings.next,
                    tint = scheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/**
 * Interactive Material 3 Expressive wavy playback progress slider:
 * animates a gentle sine wave along the active track while playing, flattening smoothly
 * when paused or scrubbing, with a crisp vertical pill thumb.
 */
@Composable
internal fun M3WavyProgressSlider(
    value: Float,
    isPlaying: Boolean,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    activeColor: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    modifier: Modifier = Modifier,
) {
    val reduceAnim = LocalReduceAnimation.current
    var dragging by remember { mutableStateOf(false) }
    val waveAmplitudeFactor by animateFloatAsState(
        targetValue = if (isPlaying && !dragging && !reduceAnim) 1f else 0f,
        animationSpec = tween(260),
        label = "m3WaveAmp",
    )
    val phaseTransition = rememberInfiniteTransition(label = "m3WavePhase")
    val wavePhase by phaseTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "m3WavePhaseAngle",
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(32.dp)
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
                        dragging = true
                        val frac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onValueChange(frac)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val frac = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onValueChange(frac)
                    },
                    onDragEnd = {
                        dragging = false
                        onValueChangeFinished()
                    },
                    onDragCancel = {
                        dragging = false
                        onValueChangeFinished()
                    },
                )
            },
    ) {
        val cy = size.height * 0.5f
        val thumbW = 5.dp.toPx()
        val thumbH = 18.dp.toPx()
        val strokeW = 4.dp.toPx()
        val clamped = value.coerceIn(0f, 1f)
        val thumbX = (clamped * size.width).coerceIn(thumbW, size.width - thumbW)

        // Inactive portion (straight rounded bar)
        if (thumbX + thumbW < size.width) {
            drawLine(
                color = trackColor,
                start = Offset(thumbX + thumbW, cy),
                end = Offset(size.width - strokeW * 0.5f, cy),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )
        }

        // Active portion (animated gentle sine wave when playing)
        val activeEnd = (thumbX - thumbW).coerceAtLeast(strokeW * 0.5f)
        val amp = 3.2.dp.toPx() * waveAmplitudeFactor
        if (amp < 0.2f) {
            drawLine(
                color = activeColor,
                start = Offset(strokeW * 0.5f, cy),
                end = Offset(activeEnd, cy),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )
        } else {
            val wavePath = Path()
            val wavelengthPx = 22.dp.toPx()
            val stepPx = 3.dp.toPx()
            var x = strokeW * 0.5f
            var started = false
            while (x <= activeEnd) {
                val edgeTaper = ((activeEnd - x) / 10.dp.toPx()).coerceIn(0f, 1f)
                val y = cy + sin((x / wavelengthPx) * (2.0 * PI) - wavePhase).toFloat() * amp * edgeTaper
                if (!started) {
                    wavePath.moveTo(x, y)
                    started = true
                } else {
                    wavePath.lineTo(x, y)
                }
                x += stepPx
            }
            if (started) {
                wavePath.lineTo(activeEnd, cy)
                drawPath(
                    path = wavePath,
                    color = activeColor,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }

        // Expressive M3 vertical pill thumb
        drawRoundRect(
            color = activeColor,
            topLeft = Offset(thumbX - thumbW * 0.5f, cy - thumbH * 0.5f),
            size = Size(thumbW, thumbH),
            cornerRadius = CornerRadius(thumbW * 0.5f, thumbW * 0.5f),
        )
    }
}

@Composable
internal fun M3SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
            color = scheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onClick != null) {
            if (!actionLabel.isNullOrBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier
                        .padding(start = 10.dp)
                        .clip(CircleShape)
                        .background(scheme.surfaceContainerHigh)
                        .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.28f), CircleShape)
                        .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = scheme.onSurface,
                        maxLines = 1,
                    )
                    Icon(
                        imageVector = SonataIcons.ChevronRight,
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(scheme.surfaceContainerHigh)
                        .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.32f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.ChevronRight,
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun M3ExpressiveTrackRow(
    track: AndroidTrack,
    isCurrent: Boolean,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onOptions: (Rect?) -> Unit,
    onLongClick: ((Rect?) -> Unit)? = null,
    modifier: Modifier = Modifier,
    indexBadge: Int? = null,
    showLikeButton: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val rowBounds = rememberLayoutBoundsHolder()
    val optBounds = rememberLayoutBoundsHolder()
    val thumbUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(ROW_ART_PX) }
    val artReq = rememberArtworkRequest(thumbUrl, ROW_ART_PX, ROW_ART_PX)
    val rowShape = RoundedCornerShape(16.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .heightIn(min = 62.dp)
            .onGloballyPositioned { rowBounds.coordinates = it }
            .clip(rowShape)
            .background(if (isCurrent) scheme.secondaryContainer.copy(alpha = 0.58f) else Color.Transparent)
            .then(
                if (isCurrent) {
                    Modifier.border(0.85.dp, scheme.primary.copy(alpha = 0.26f), rowShape)
                } else {
                    Modifier
                },
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { cb ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        cb(rowBounds.boundsInRoot())
                    }
                },
            )
            .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (indexBadge != null) {
            Text(
                text = indexBadge.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = if (isCurrent) scheme.primary else scheme.onSurfaceVariant,
                modifier = Modifier.width(22.dp),
            )
        }

        Box(
            modifier = Modifier
                .size(50.dp)
                .clip(M3TrackArtShape)
                .background(scheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (artReq != null) {
                AsyncImage(
                    model = artReq,
                    contentDescription = track.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            if (isCurrent && isPlaying) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(scheme.scrim.copy(alpha = 0.42f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.GraphicEq,
                        contentDescription = null,
                        tint = scheme.primaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold,
                ),
                color = if (isCurrent) scheme.onSecondaryContainer else scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = buildString {
                append(track.artist)
                if (track.album.isNotBlank()) {
                    append(" · ")
                    append(track.album)
                }
            }
            Text(
                text = sub,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (showLikeButton) {
            dev.sonata.android.ui.TrackRowLikeButton(
                trackId = track.id,
                likedTint = scheme.primary,
                unlikedTint = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                buttonSize = 36.dp,
                iconSize = 18.dp,
            )
        }
        Box(
            modifier = Modifier
                .size(44.dp)
                .onGloballyPositioned { optBounds.coordinates = it }
                .clip(CircleShape)
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onOptions(optBounds.boundsInRoot())
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = SonataIcons.MoreVert,
                contentDescription = LocalSonataStrings.current.options,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
