/*
 * Material 3 Expressive shared chrome: toggleable Liquid Glass or tonal top bar,
 * wavy playback progress scrubber, and expressive row primitives.
 */
package dev.sonata.android.ui.themes.material3

import android.content.Intent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.sonata.android.AndroidTab
import dev.sonata.android.AvatarCircleContent
import dev.sonata.android.DetailShareIcon
import dev.sonata.android.LocalLiquidGlassEnabled
import dev.sonata.android.LocalReduceAnimation
import dev.sonata.android.LocalReduceDynamicBlur
import dev.sonata.android.adaptiveLiquidGlass
import dev.sonata.android.buildShareUrlForCollection
import dev.sonata.android.isGlassSupported
import dev.sonata.android.ui.LocalSearchFieldOnSurface
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SearchField
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataThemeHeaderLogo
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.localizeMoodTitle
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.theme.SonataMotion
import dev.sonata.android.viewmodel.AppNavigationUiState
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidTrack
import kotlin.math.PI
import kotlin.math.sin

internal val M3CardShape = RoundedCornerShape(16.dp)
internal val M3HeroShape = RoundedCornerShape(28.dp)
internal val M3TrackArtShape = RoundedCornerShape(12.dp)

@Composable
private fun M3TopChromeIconButton(
    onClick: () -> Unit,
    glassOn: Boolean,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    if (glassOn) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .adaptiveLiquidGlass(
                    shape = CircleShape,
                    fallbackColor = scheme.surfaceContainerHigh,
                )
                .clip(CircleShape)
                .clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    } else {
        FilledTonalIconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.size(48.dp),
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = scheme.surfaceContainerHigh,
                contentColor = scheme.onSurface,
            ),
            content = content,
        )
    }
}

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
    val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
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
            .heightIn(min = 56.dp)
            .padding(horizontal = PAGE_GUTTER),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showBack) {
            M3TopChromeIconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onBack()
                },
                glassOn = glassOn,
            ) {
                Icon(
                    imageVector = SonataIcons.ChevronLeft,
                    contentDescription = strings.back,
                    tint = scheme.onSurface,
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        if (showSearch) {
            if (glassOn) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp)
                        .adaptiveLiquidGlass(
                            shape = CircleShape,
                            fallbackColor = scheme.surfaceContainerHigh,
                        )
                        .clip(CircleShape),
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
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp),
                    color = scheme.surfaceContainerHigh,
                    shape = CircleShape,
                    tonalElevation = 2.dp,
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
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
            M3TopChromeIconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onShareClick()
                },
                glassOn = glassOn,
            ) {
                Icon(
                    imageVector = DetailShareIcon,
                    contentDescription = strings.share,
                    tint = scheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        } else if (!showListeningHistory) {
            M3TopChromeIconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onHistoryClick()
                },
                glassOn = glassOn,
                enabled = isInteractive,
            ) {
                Icon(
                    imageVector = SonataIcons.History,
                    contentDescription = strings.listeningHistory,
                    tint = scheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        AvatarCircleContent(
            profile = accountProfile,
            signedIn = signedIn,
            size = 42.dp,
            enabled = isInteractive,
            touchSize = 48.dp,
            onClick = onAvatarClick,
        )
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
        animationSpec = SonataMotion.snappySpec(reduceAnim),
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
            .height(48.dp)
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
                TextButton(
                    onClick = onClick,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .heightIn(min = 48.dp),
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                    )
                    Spacer(Modifier.width(2.dp))
                    Icon(
                        imageVector = SonataIcons.ChevronRight,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                FilledTonalIconButton(
                    onClick = onClick,
                    modifier = Modifier.size(48.dp),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = scheme.surfaceContainerHigh,
                        contentColor = scheme.onSurfaceVariant,
                    ),
                ) {
                    Icon(
                        imageVector = SonataIcons.ChevronRight,
                        contentDescription = title,
                        modifier = Modifier.size(20.dp),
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
            .background(if (isCurrent) scheme.secondaryContainer else Color.Transparent)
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
                buttonSize = 48.dp,
                iconSize = 20.dp,
            )
        }
        IconButton(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onOptions(optBounds.boundsInRoot())
            },
            modifier = Modifier
                .size(48.dp)
                .onGloballyPositioned { optBounds.coordinates = it },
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
