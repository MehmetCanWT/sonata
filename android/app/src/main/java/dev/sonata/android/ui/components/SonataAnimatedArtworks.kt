package dev.sonata.android.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.sonata.android.LocalReduceAnimation
import dev.sonata.android.ui.theme.LocalLunariaColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val TWO_PI = (2.0 * PI).toFloat()

/**
 * Zero-recomposition scroll state tracker updated by scrollable list containers.
 *
 * Read synchronously inside [SharedArtClock] and [dev.sonata.android.ui.player.CardCanvasSurface]
 * without triggering Compose recomposition or DisposableEffect churn on swipe start/stop.
 */
object ScrollActivityTracker {
    @Volatile
    var isScrolling: Boolean = false
        private set

    private val count = AtomicInteger(0)

    fun setScrolling(active: Boolean) {
        val next = if (active) {
            count.incrementAndGet()
        } else {
            count.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        }
        isScrolling = next > 0
    }
}

/**
 * Single shared ~60fps frame clock for all visible decorative station & mood artworks.
 *
 * Replaces per-card `rememberInfiniteTransition` instances with one Choreographer-synced
 * clock (`AndroidUiDispatcher.Main`) that holds steady with zero draw invalidations while
 * [ScrollActivityTracker.isScrolling] is active and runs only while foregrounded and
 * `LocalReduceAnimation` is false.
 */
private object SharedArtClock {
    private const val MIN_FRAME_STEP_NANOS = 16_000_000L // ~60fps cap on 120Hz displays

    private val scope = CoroutineScope(SupervisorJob() + AndroidUiDispatcher.Main)
    private val elapsedMs = mutableLongStateOf(0L)
    private var subscribers = 0
    private var job: Job? = null

    val state: State<Long> get() = elapsedMs

    fun acquire() {
        subscribers++
        if (subscribers == 1 && job == null) {
            job = scope.launch {
                var lastNanos = 0L
                while (isActive) {
                    withFrameNanos { frameNanos ->
                        if (lastNanos == 0L || ScrollActivityTracker.isScrolling) {
                            // Hold elapsedMs steady during active scroll: zero draw invalidations.
                            lastNanos = frameNanos
                        } else {
                            val delta = frameNanos - lastNanos
                            if (delta >= MIN_FRAME_STEP_NANOS) {
                                // Clamp delta so returning from pause/scroll resumes smoothly without jumping.
                                val clampedMs = (delta / 1_000_000L).coerceIn(0L, 100L)
                                if (clampedMs > 0L) {
                                    elapsedMs.longValue += clampedMs
                                }
                                lastNanos = frameNanos
                            }
                        }
                    }
                }
            }
        }
    }

    fun release() {
        subscribers = (subscribers - 1).coerceAtLeast(0)
        if (subscribers == 0) {
            job?.cancel()
            job = null
        }
    }
}

@Composable
private fun rememberSharedArtClockMs(): State<Long> {
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val reduceAnimation = LocalReduceAnimation.current
    val shouldRun = isResumed && !reduceAnimation

    DisposableEffect(shouldRun) {
        if (shouldRun) SharedArtClock.acquire()
        onDispose {
            if (shouldRun) SharedArtClock.release()
        }
    }

    return SharedArtClock.state
}

/**
 * Always-animated personal station artwork featuring theme-adaptive flowing gossamer
 * aurora silk ribbons, a 3D translucent lunar glass sphere, and drifting light bokeh.
 */
@Composable
fun SonataPersonalStationArt(
    title: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val clockMs = rememberSharedArtClockMs()
    val seed = remember(title) { (title.hashCode() and 0x7FFF_FFFF) % 360 }
    val isDark = tokens.isDark

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .drawWithCache {
                val w = size.width
                val h = size.height
                val cx = w * 0.50f
                val cy = h * 0.44f
                val minDim = size.minDimension
                val haloR = minDim * 0.56f
                val sphereR = minDim * 0.18f
                val ribbonSpan = w * 1.16f
                val startX = cx - ribbonSpan * 0.5f

                val bgColors = when {
                    !isDark -> listOf(Color(0xFF2C2C2E), Color(0xFF3A3A3C), Color(0xFF1C1C1E))
                    else -> listOf(Color(0xFF141416), Color(0xFF262629), Color(0xFF0A0A0C))
                }
                val primaryGlow = Color(0xFFE5E5EA)
                val secondaryGlow = Color(0xFF8E8E93)
                val tertiaryGlow = Color(0xFFFFFFFF)

                val bgBrush = Brush.linearGradient(
                    colors = bgColors,
                    start = Offset.Zero,
                    end = Offset(w, h),
                )
                val haloBrush = Brush.radialGradient(
                    colors = listOf(
                        tertiaryGlow.copy(alpha = 0.44f),
                        primaryGlow.copy(alpha = 0.28f),
                        secondaryGlow.copy(alpha = 0.10f),
                        secondaryGlow.copy(alpha = 0f),
                    ),
                    center = Offset.Zero,
                    radius = haloR,
                )
                val ribbonBrushA = Brush.horizontalGradient(
                    colors = listOf(
                        secondaryGlow.copy(alpha = 0f),
                        secondaryGlow.copy(alpha = 0.72f),
                        Color.White.copy(alpha = 0.90f),
                        primaryGlow.copy(alpha = 0.78f),
                        primaryGlow.copy(alpha = 0f),
                    ),
                    startX = startX,
                    endX = startX + ribbonSpan,
                )
                val ribbonBrushB = Brush.horizontalGradient(
                    colors = listOf(
                        tertiaryGlow.copy(alpha = 0f),
                        tertiaryGlow.copy(alpha = 0.65f),
                        primaryGlow.copy(alpha = 0.85f),
                        secondaryGlow.copy(alpha = 0.65f),
                        secondaryGlow.copy(alpha = 0f),
                    ),
                    startX = startX,
                    endX = startX + ribbonSpan,
                )
                val sphereBrush = Brush.radialGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.94f),
                        tertiaryGlow.copy(alpha = 0.70f),
                        secondaryGlow.copy(alpha = 0.42f),
                        Color(0xFF161618).copy(alpha = 0.60f),
                    ),
                    center = Offset(-sphereR * 0.34f, -sphereR * 0.34f),
                    radius = sphereR * 1.45f,
                )
                val auroraWideStroke = Stroke(width = minDim * 0.12f, cap = StrokeCap.Round)
                val auroraCoreStroke = Stroke(width = minDim * 0.036f, cap = StrokeCap.Round)
                val auroraRimStroke = Stroke(width = minDim * 0.011f, cap = StrokeCap.Round)
                val sphereRimStroke = Stroke(width = minDim * 0.012f)
                val pathA = Path()
                val pathB = Path()
                val pathC = Path()
                val basePhaseOffset = (seed / 360f) * TWO_PI

                onDrawBehind {
                    val phase = (clockMs.value % 18_000L) / 18_000f
                    val t = phase * TWO_PI + basePhaseOffset
                    clipRect {
                        drawRect(brush = bgBrush)

                        // Sweeping ambient aura behind ribbon folds (integer-periodic)
                        translate(
                            left = cx + cos(t) * minDim * 0.05f,
                            top = cy + sin(t) * minDim * 0.04f,
                        ) {
                            drawCircle(
                                brush = haloBrush,
                                radius = haloR,
                                center = Offset.Zero,
                            )
                        }

                        // Multi-layered 3D gossamer aurora silk ribbons (strictly integer time multiples)
                        pathA.reset()
                        pathB.reset()
                        pathC.reset()
                        val steps = 20
                        for (i in 0..steps) {
                            val u = i / steps.toFloat()
                            val x = startX + ribbonSpan * u
                            val yA = cy + sin(u * TWO_PI * 1.15f + t) * minDim * 0.16f - (u - 0.5f) * minDim * 0.14f
                            val yB = cy + cos(u * TWO_PI * 0.95f - t) * minDim * 0.14f + (u - 0.5f) * minDim * 0.10f
                            val yC = cy * 0.86f + sin(u * TWO_PI * 1.55f + t * 2f) * minDim * 0.11f
                            if (i == 0) {
                                pathA.moveTo(x, yA)
                                pathB.moveTo(x, yB)
                                pathC.moveTo(x, yC)
                            } else {
                                pathA.lineTo(x, yA)
                                pathB.lineTo(x, yB)
                                pathC.lineTo(x, yC)
                            }
                        }

                        drawPath(path = pathC, color = tertiaryGlow.copy(alpha = 0.22f), style = auroraWideStroke)
                        drawPath(path = pathA, color = primaryGlow.copy(alpha = 0.26f), style = auroraWideStroke)
                        drawPath(path = pathA, brush = ribbonBrushA, style = auroraCoreStroke)
                        drawPath(path = pathB, brush = ribbonBrushB, style = auroraCoreStroke)
                        drawPath(path = pathA, color = Color.White.copy(alpha = 0.68f), style = auroraRimStroke)
                        drawPath(path = pathC, color = Color.White.copy(alpha = 0.42f), style = auroraRimStroke)

                        // Floating light bokeh particles along the silk crests (integer-periodic)
                        for (p in 0 until 9) {
                            val angle = t + p * (TWO_PI / 9f)
                            val dist = minDim * (0.24f + (p % 3) * 0.08f)
                            val bx = cx + cos(angle) * dist
                            val by = cy + sin(angle) * dist * 0.68f
                            val twinkle = 0.45f + 0.55f * (0.5f + 0.5f * sin(t * 2f + p * 1.2f))
                            drawCircle(
                                color = if (p % 2 == 0) tertiaryGlow else Color.White,
                                alpha = twinkle * 0.72f,
                                radius = minDim * (0.011f + (p % 3) * 0.004f),
                                center = Offset(bx, by),
                            )
                        }

                        // Central 3D translucent glass core sphere (integer-periodic)
                        val sphereCx = cx + sin(t) * minDim * 0.025f
                        val sphereCy = cy + cos(t) * minDim * 0.025f
                        translate(left = sphereCx, top = sphereCy) {
                            drawCircle(
                                color = primaryGlow.copy(alpha = 0.34f),
                                radius = sphereR * 1.32f,
                                center = Offset.Zero,
                            )
                            drawCircle(
                                brush = sphereBrush,
                                radius = sphereR,
                                center = Offset.Zero,
                            )
                            drawCircle(
                                color = Color.White.copy(alpha = 0.78f),
                                radius = sphereR,
                                center = Offset.Zero,
                                style = sphereRimStroke,
                            )
                        }
                    }
                }
            },
    )
}

/**
 * Always-animated discovery station artwork featuring perspective light-trail horizons,
 * a luminous prism crest wave mesh, and glowing stardust bokeh matched to the active theme.
 */
@Composable
fun SonataDiscoveryStationArt(
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val clockMs = rememberSharedArtClockMs()
    val isDark = tokens.isDark

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .drawWithCache {
                val w = size.width
                val h = size.height
                val cx = w * 0.50f
                val cy = h * 0.42f
                val minDim = size.minDimension

                val bgColors = when {
                    !isDark -> listOf(Color(0xFF262629), Color(0xFF3A3A3C), Color(0xFF161618))
                    else -> listOf(Color(0xFF111113), Color(0xFF222226), Color(0xFF09090B))
                }
                val trailPrimary = Color(0xFFD1D1D6)
                val trailAccent = Color(0xFF8E8E93)
                val sunHighlight = Color(0xFFFFFFFF)

                val bgBrush = Brush.linearGradient(
                    colors = bgColors,
                    start = Offset(0f, 0f),
                    end = Offset(w, h),
                )
                val horizonR = minDim * 0.36f
                val horizonBrush = Brush.radialGradient(
                    colors = listOf(
                        sunHighlight.copy(alpha = 0.86f),
                        trailAccent.copy(alpha = 0.56f),
                        trailPrimary.copy(alpha = 0.22f),
                        trailPrimary.copy(alpha = 0f),
                    ),
                    center = Offset(cx, cy * 0.90f),
                    radius = horizonR,
                )
                val glowWideStroke = Stroke(width = minDim * 0.085f, cap = StrokeCap.Round)
                val glowMidStroke = Stroke(width = minDim * 0.036f, cap = StrokeCap.Round)
                val glowHotStroke = Stroke(width = minDim * 0.014f, cap = StrokeCap.Round)
                val trailPathA = Path()
                val trailPathB = Path()
                val trailPathC = Path()

                onDrawBehind {
                    val phase = (clockMs.value % 16_000L) / 16_000f
                    val t = phase * TWO_PI
                    clipRect {
                        drawRect(brush = bgBrush)

                        // Horizon bloom
                        drawCircle(
                            brush = horizonBrush,
                            radius = horizonR,
                            center = Offset(cx, cy * 0.90f),
                        )

                        // Sweeping 3D wave dot crest above horizon
                        val cols = 16
                        val rows = 5
                        for (r in 0 until rows) {
                            val rf = r / (rows - 1f)
                            val yBase = h * (0.14f + rf * 0.22f)
                            for (c in 0 until cols) {
                                val cf = c / (cols - 1f)
                                val dx = w * (0.06f + cf * 0.88f)
                                val dy = yBase - sin(cf * TWO_PI * 1.3f + t + rf * 2.1f) * h * 0.045f
                                val alpha = (0.28f + (1f - rf) * 0.52f).coerceIn(0f, 1f)
                                drawCircle(
                                    color = if (c % 2 == 0) sunHighlight else trailPrimary,
                                    alpha = alpha,
                                    radius = minDim * (0.008f + rf * 0.004f),
                                    center = Offset(dx, dy),
                                )
                            }
                        }

                        // Perspective highway light trails converging toward upper horizon
                        val drift = sin(t) * w * 0.06f
                        val lift = cos(t) * h * 0.035f
                        trailPathA.reset()
                        trailPathA.moveTo(w * 0.14f, h * 0.92f)
                        trailPathA.cubicTo(
                            w * 0.28f,
                            h * (0.58f + lift / h),
                            cx - drift,
                            cy * 1.05f,
                            w * 0.64f,
                            h * 0.24f,
                        )
                        trailPathB.reset()
                        trailPathB.moveTo(w * 0.34f, h * 0.96f)
                        trailPathB.cubicTo(
                            w * 0.44f,
                            h * 0.64f,
                            cx + drift * 0.8f,
                            cy * 1.12f,
                            w * 0.78f,
                            h * 0.28f,
                        )
                        trailPathC.reset()
                        trailPathC.moveTo(w * 0.86f, h * 0.92f)
                        trailPathC.cubicTo(
                            w * 0.68f,
                            h * (0.56f - lift / h),
                            cx + drift,
                            cy * 1.04f,
                            w * 0.42f,
                            h * 0.24f,
                        )

                        drawPath(trailPathA, color = trailPrimary.copy(alpha = 0.28f), style = glowWideStroke)
                        drawPath(trailPathA, color = trailPrimary.copy(alpha = 0.78f), style = glowMidStroke)
                        drawPath(trailPathA, color = sunHighlight.copy(alpha = 0.96f), style = glowHotStroke)

                        drawPath(trailPathC, color = trailAccent.copy(alpha = 0.30f), style = glowWideStroke)
                        drawPath(trailPathC, color = trailAccent.copy(alpha = 0.80f), style = glowMidStroke)
                        drawPath(trailPathC, color = sunHighlight.copy(alpha = 0.96f), style = glowHotStroke)

                        drawPath(trailPathB, color = trailAccent.copy(alpha = 0.22f), style = glowMidStroke)
                        drawPath(trailPathB, color = sunHighlight.copy(alpha = 0.72f), style = glowHotStroke)

                        // Luminous sun/moon diamond crest
                        val moonCoreR = minDim * 0.085f
                        drawCircle(
                            color = sunHighlight.copy(alpha = 0.92f),
                            radius = moonCoreR,
                            center = Offset(cx, cy * 0.90f),
                        )
                    }
                }
            },
    )
}

