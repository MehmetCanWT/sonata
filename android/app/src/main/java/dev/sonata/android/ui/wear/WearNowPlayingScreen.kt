package dev.sonata.android.ui.wear

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ButtonGroup
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import coil3.compose.AsyncImage
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.data.CanvasMedia
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalWearStrings
import dev.sonata.android.ui.player.CanvasVideoSurface
import dev.sonata.android.viewmodel.PlaybackUiState
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

private const val RING_START_ANGLE_DEG = 120f
private const val RING_END_ANGLE_DEG = 60f
private const val RING_SWEEP_DEG = 300f

internal fun ringPointToFraction(x: Float, y: Float, size: IntSize): Float? {
    if (size.width <= 0 || size.height <= 0) return null
    val cx = size.width / 2f
    val cy = size.height / 2f
    val radius = min(cx, cy)
    val dist = hypot(x - cx, y - cy)
    if (dist < radius * 0.72f) return null

    val deg = ((atan2((y - cy).toDouble(), (x - cx).toDouble()) * 180.0 / PI) + 360.0) % 360.0
    val offsetFromStart = (deg - RING_START_ANGLE_DEG.toDouble() + 360.0) % 360.0
    return when {
        offsetFromStart <= RING_SWEEP_DEG -> (offsetFromStart / RING_SWEEP_DEG).toFloat().coerceIn(0f, 1f)
        offsetFromStart < 330.0 -> 1f
        else -> 0f
    }
}

@Composable
internal fun WearNowPlayingScreen(
    playbackState: PlaybackUiState,
    clock: PlaybackClockState,
    currentCanvas: CanvasMedia?,
    animatedArtworkEnabled: Boolean,
    isPageVisible: Boolean,
    activeConnectDeviceName: String?,
    isLiked: Boolean,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onToggleLike: (String) -> Unit,
    onToggleShuffle: () -> Unit,
    onOpenPlaylists: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenQueue: () -> Unit,
) {
    val strings = LocalWearStrings.current
    val track = playbackState.activeTrack
    val rawAccent = rememberWearArtworkAccent(track?.thumbnailUrl)
    val accent by animateColorAsState(
        targetValue = rawAccent,
        animationSpec = tween(durationMillis = 550),
        label = "wear_now_playing_accent",
    )

    val liveFraction = computeWearProgressFraction(clock.positionMs, clock.durationMs)
    var isScrubbing by remember(track?.id) { mutableStateOf(false) }
    var scrubFraction by remember(track?.id) { mutableFloatStateOf(0f) }
    val shownFraction = if (isScrubbing) scrubFraction else liveFraction
    val shownPosMs = if (isScrubbing && clock.durationMs > 0L) {
        (scrubFraction * clock.durationMs.toFloat()).toLong()
    } else {
        clock.positionMs
    }

    ScreenScaffold { _ ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .pointerInput(track?.id, clock.durationMs) {
                    if (track == null || clock.durationMs <= 0L) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startFrac = ringPointToFraction(down.position.x, down.position.y, size)
                            ?: return@awaitEachGesture
                        down.consume()
                        isScrubbing = true
                        scrubFraction = startFrac
                        var latestFrac = startFrac
                        var completed = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                completed = true
                                break
                            }
                            change.consume()
                            val nextFrac = ringPointToFraction(change.position.x, change.position.y, size)
                            if (nextFrac != null) {
                                latestFrac = nextFrac
                                scrubFraction = nextFrac
                            }
                        }
                        isScrubbing = false
                        if (completed) {
                            onSeekTo((latestFrac * clock.durationMs.toFloat()).toLong())
                        }
                    }
                },
        ) {
            var canvasFirstFrameReady by remember(track?.id, currentCanvas) { mutableStateOf(false) }
            val isCanvasVisible = track != null &&
                animatedArtworkEnabled &&
                currentCanvas != null &&
                isPageVisible &&
                playbackState.isPlaying

            if (track != null && !track.thumbnailUrl.isNullOrBlank() && !(isCanvasVisible && canvasFirstFrameReady)) {
                AsyncImage(
                    model = track.thumbnailUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(0.42f),
                )
            }
            if (track != null && animatedArtworkEnabled && currentCanvas != null) {
                CanvasVideoSurface(
                    media = currentCanvas,
                    isVisible = isCanvasVisible,
                    preferPortrait = false,
                    onFirstFrame = { canvasFirstFrameReady = true },
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(if (canvasFirstFrameReady && isCanvasVisible) 0.75f else 0f),
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                if (track != null) accent.copy(alpha = 0.18f) else Color(0xFF1A1E2B),
                                Color.Black.copy(alpha = 0.68f),
                                Color.Black.copy(alpha = 0.94f),
                            ),
                        ),
                    ),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.72f),
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.84f),
                            ),
                        ),
                    ),
            )

            if (track != null) {
                val ringPadding = 7.dp
                val strokeDp = 4.5.dp
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(ringPadding),
                ) {
                    val strokePx = strokeDp.toPx()
                    val diameter = min(size.width, size.height) - strokePx
                    val topLeft = Offset(
                        x = (size.width - diameter) / 2f,
                        y = (size.height - diameter) / 2f,
                    )
                    val arcSize = Size(diameter, diameter)
                    drawArc(
                        color = Color.White.copy(alpha = 0.16f),
                        startAngle = RING_START_ANGLE_DEG,
                        sweepAngle = RING_SWEEP_DEG,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round),
                    )
                    if (shownFraction > 0.001f) {
                        drawArc(
                            color = accent,
                            startAngle = RING_START_ANGLE_DEG,
                            sweepAngle = RING_SWEEP_DEG * shownFraction,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round),
                        )
                    }
                    if (clock.durationMs > 0L) {
                        val ringRadius = diameter / 2f
                        val angleRad = Math.toRadians((RING_START_ANGLE_DEG + shownFraction * RING_SWEEP_DEG).toDouble())
                        val thumbCenter = Offset(
                            x = size.width / 2f + (ringRadius * cos(angleRad)).toFloat(),
                            y = size.height / 2f + (ringRadius * sin(angleRad)).toFloat(),
                        )
                        drawCircle(
                            color = Color.Black.copy(alpha = 0.45f),
                            radius = if (isScrubbing) 7.dp.toPx() else 5.5.dp.toPx(),
                            center = thumbCenter,
                        )
                        drawCircle(
                            color = Color.White,
                            radius = if (isScrubbing) 5.5.dp.toPx() else 4.dp.toPx(),
                            center = thumbCenter,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 30.dp)
                    .padding(top = 36.dp, bottom = 30.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                if (track == null) {
                    val playlistsInteraction = remember { MutableInteractionSource() }
                    val searchInteraction = remember { MutableInteractionSource() }

                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .border(1.dp, Color.White.copy(alpha = 0.16f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SonataIcons.MusicNote,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = strings.noTrackPlaying,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = strings.pickMusicHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    ButtonGroup(modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = onOpenPlaylists,
                            colors = ButtonDefaults.filledTonalButtonColors(),
                            interactionSource = playlistsInteraction,
                            modifier = Modifier.animateWidth(playlistsInteraction),
                            icon = {
                                Icon(
                                    imageVector = SonataIcons.Queue,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = strings.browsePlaylistsAction,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                        Button(
                            onClick = onOpenSearch,
                            colors = ButtonDefaults.buttonColors(),
                            interactionSource = searchInteraction,
                            modifier = Modifier.animateWidth(searchInteraction),
                            icon = {
                                Icon(
                                    imageVector = SonataIcons.Search,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = strings.searchSongsAction,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                } else {
                    if (!activeConnectDeviceName.isNullOrBlank()) {
                        WearGlassBadge(
                            text = strings.playingOnDevice(activeConnectDeviceName),
                            dotColor = WearConnectedGreen,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    } else if (playbackState.isBuffering) {
                        WearGlassBadge(
                            text = strings.bufferingStatus,
                            dotColor = accent,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }

                    Text(
                        text = track.title,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalIconButton(
                            onClick = onPrevious,
                            enabled = playbackState.hasPrevious(clock.positionMs),
                            shapes = IconButtonDefaults.animatedShapes(),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = Color.White.copy(alpha = 0.14f),
                                contentColor = Color.White,
                                disabledContainerColor = Color.White.copy(alpha = 0.06f),
                                disabledContentColor = Color.White.copy(alpha = 0.35f),
                            ),
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = SonataIcons.SkipPrevious,
                                contentDescription = strings.previousAction,
                                modifier = Modifier.size(18.dp),
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(54.dp)
                                .clip(CircleShape)
                                .background(accent.copy(alpha = 0.22f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            FilledIconButton(
                                onClick = onTogglePlayPause,
                                shapes = IconButtonDefaults.animatedShapes(),
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = accent,
                                    contentColor = Color(0xFF090A0D),
                                ),
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    imageVector = if (playbackState.isPlaying) {
                                        SonataIcons.Pause
                                    } else {
                                        SonataIcons.Play
                                    },
                                    contentDescription = if (playbackState.isPlaying) {
                                        strings.pauseAction
                                    } else {
                                        strings.playAction
                                    },
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }

                        FilledTonalIconButton(
                            onClick = onNext,
                            enabled = playbackState.hasNext,
                            shapes = IconButtonDefaults.animatedShapes(),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = Color.White.copy(alpha = 0.14f),
                                contentColor = Color.White,
                                disabledContainerColor = Color.White.copy(alpha = 0.06f),
                                disabledContentColor = Color.White.copy(alpha = 0.35f),
                            ),
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = SonataIcons.SkipNext,
                                contentDescription = strings.nextAction,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable { onToggleLike(track.id) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (isLiked) SonataIcons.HeartFilled else SonataIcons.Heart,
                                contentDescription = strings.likeAction,
                                tint = if (isLiked) WearLikedRose else Color.White.copy(alpha = 0.78f),
                                modifier = Modifier.size(16.dp),
                            )
                        }

                        Text(
                            text = "${formatWearDurationMs(shownPosMs)} / ${formatWearDurationMs(clock.durationMs)}",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFeatureSettings = "tnum",
                            ),
                            color = if (isScrubbing) accent else Color.White.copy(alpha = 0.90f),
                            maxLines = 1,
                            softWrap = false,
                        )

                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable(
                                    onClick = if (playbackState.queue.size > 1) onOpenQueue else onToggleShuffle,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (playbackState.queue.size > 1) {
                                    SonataIcons.Queue
                                } else {
                                    SonataIcons.Shuffle
                                },
                                contentDescription = if (playbackState.queue.size > 1) {
                                    strings.queueShortcutAction
                                } else {
                                    strings.shuffleAction
                                },
                                tint = if (playbackState.shuffleEnabled) {
                                    accent
                                } else {
                                    Color.White.copy(alpha = 0.78f)
                                },
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
