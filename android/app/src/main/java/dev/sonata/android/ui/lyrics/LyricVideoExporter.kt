/*
 * High-resolution PNG card renderer and silent animated H.264 MP4 exporter
 * for Sonata's Lyric Share flow (Card 4:5 and Story 9:16 formats).
 */
package dev.sonata.android.ui.lyrics

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path as AndroidPath
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Surface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import dev.sonata.android.ui.ArtworkPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidLyricWord
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

enum class LyricShareFormat {
    VIDEO,
    IMAGE,
}

enum class LyricShareStyle {
    GRADIENT,
    AMBIENT,
    CLASSIC,
}

data class LyricShareLineItem(
    val index: Int,
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val words: List<AndroidLyricWord> = emptyList(),
    val isCounterVoice: Boolean = false,
)

fun buildLyricShareLines(
    lyrics: List<AndroidLyricLine>,
    durationMs: Long,
): List<LyricShareLineItem> {
    if (lyrics.isEmpty()) return emptyList()
    val cleaned = lyrics.map { line ->
        line.text.trim()
            .removePrefix("v2:").removePrefix("V2:")
            .removePrefix("v1:").removePrefix("V1:")
            .removePrefix("bg:").removePrefix("BG:")
            .trim()
    }
    return lyrics.mapIndexedNotNull { idx, line ->
        val clean = cleaned[idx]
        if (clean.isBlank()) return@mapIndexedNotNull null
        val startMs = (line.timeSecs * 1000.0).toLong().coerceAtLeast(0L)
        val wordEndMs = line.words.maxOfOrNull {
            ((it.endSecs ?: (it.startSecs + 0.45)) * 1000.0).toLong()
        }
        val nextStartMs = ((idx + 1) until lyrics.size)
            .firstOrNull { cleaned[it].isNotBlank() }
            ?.let { (lyrics[it].timeSecs * 1000.0).toLong() }
            ?: durationMs.takeIf { it > startMs + 500L }
            ?: (startMs + 3_000L)
        val endMs = maxOf(wordEndMs ?: 0L, nextStartMs, startMs + 1_200L)
        val rawTrim = line.text.trim()
        val isCounter = line.isCounterVoice ||
            rawTrim.startsWith("v2:", ignoreCase = true) ||
            rawTrim.startsWith("bg:", ignoreCase = true)
        LyricShareLineItem(
            index = idx,
            text = clean,
            startMs = startMs,
            endMs = endMs,
            words = line.words,
            isCounterVoice = isCounter,
        )
    }
}

internal data class LyricShareCardPalette(
    val gradientTop: Color,
    val gradientMid: Color,
    val gradientBottom: Color,
    val glowPrimary: Color,
    val glowSecondary: Color,
    val ambientBgBase: Color,
    val ambientBlobA: Color,
    val ambientBlobB: Color,
    val classicCardBg: Color,
    val classicAccentSheen: Color,
    val strokeColor: Color,
)

internal fun buildLyricShareCardPalette(artPalette: ArtworkPalette): LyricShareCardPalette {
    val artPrimary = artPalette.meshColors.getOrNull(0) ?: artPalette.accent
    val artSecondary = artPalette.meshColors.getOrNull(1) ?: artPalette.wash
    val artDeep = artPalette.meshColors.getOrNull(3) ?: artPalette.background

    val anchorTop = Color(0xFF1A1B22)
    val anchorBot = Color(0xFF0B0B10)

    val classicBase = clampClassicColor(artPrimary, artSecondary)
    val classicSheen = clampClassicSheen(classicBase)

    val ambientBase = darkenColor(artDeep, 0.52f)
    val ambientBlobA = boostSaturation(artPrimary, targetMinSat = 0.46f, targetLightness = 0.44f)
    val ambientBlobB = boostSaturation(artSecondary, targetMinSat = 0.40f, targetLightness = 0.36f)

    return LyricShareCardPalette(
        gradientTop = lerpCardColor(artDeep, anchorTop, 0.40f),
        gradientMid = lerpCardColor(artSecondary, lerpCardColor(anchorTop, artPrimary, 0.28f), 0.34f),
        gradientBottom = lerpCardColor(artDeep, anchorBot, 0.56f),
        glowPrimary = lerpCardColor(artPrimary, Color(0xFFEAEAF0), 0.24f),
        glowSecondary = lerpCardColor(artSecondary, Color(0xFFD2D4DC), 0.30f),
        ambientBgBase = ambientBase,
        ambientBlobA = ambientBlobA,
        ambientBlobB = ambientBlobB,
        classicCardBg = classicBase,
        classicAccentSheen = classicSheen,
        strokeColor = Color.White.copy(alpha = 0.20f),
    )
}

private fun clampClassicColor(primary: Color, secondary: Color): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(primary.toArgb(), hsl)
    if (hsl[1] < 0.16f) {
        ColorUtils.colorToHSL(secondary.toArgb(), hsl)
    }
    if (hsl[1] < 0.14f) {
        return Color(0xFF282B34)
    }
    hsl[1] = hsl[1].coerceIn(0.42f, 0.78f)
    hsl[2] = hsl[2].coerceIn(0.24f, 0.40f)
    return Color(ColorUtils.HSLToColor(hsl))
}

private fun clampClassicSheen(base: Color): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(base.toArgb(), hsl)
    hsl[2] = (hsl[2] + 0.10f).coerceAtMost(0.56f)
    return Color(ColorUtils.HSLToColor(hsl))
}

private fun boostSaturation(color: Color, targetMinSat: Float, targetLightness: Float): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color.toArgb(), hsl)
    if (hsl[1] >= 0.08f) {
        hsl[1] = hsl[1].coerceIn(targetMinSat, 0.85f)
    }
    hsl[2] = hsl[2].coerceIn(0.22f, targetLightness)
    return Color(ColorUtils.HSLToColor(hsl))
}

private fun darkenColor(color: Color, maxLightness: Float): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color.toArgb(), hsl)
    hsl[2] = (hsl[2] * 0.55f).coerceIn(0.06f, maxLightness)
    return Color(ColorUtils.HSLToColor(hsl))
}

internal fun lerpCardColor(a: Color, b: Color, t: Float): Color {
    val c = t.coerceIn(0f, 1f)
    return Color(
        red = a.red + (b.red - a.red) * c,
        green = a.green + (b.green - a.green) * c,
        blue = a.blue + (b.blue - a.blue) * c,
        alpha = a.alpha + (b.alpha - a.alpha) * c,
    )
}

internal data class LyricLineWindow(
    val startMs: Long,
    val endMs: Long,
)

internal data class LyricVideoTimeline(
    val windows: List<LyricLineWindow>,
    val totalDurationMs: Long,
)

internal fun buildLyricVideoTimeline(lines: List<LyricShareLineItem>): LyricVideoTimeline {
    if (lines.isEmpty()) {
        return LyricVideoTimeline(emptyList(), 4_000L)
    }
    val rawDurations = lines.map { item ->
        val span = item.endMs - item.startMs
        val charEstimate = (item.text.length * 52L).coerceIn(1_400L, 2_800L)
        if (span in 700L..5_500L) {
            span.coerceIn(1_200L, 2_800L)
        } else {
            charEstimate
        }
    }
    val rawSum = rawDurations.sum().coerceAtLeast(1L)
    val targetTotal = rawSum.coerceIn(4_200L, 10_800L)
    val scale = targetTotal.toFloat() / rawSum.toFloat()

    var cursor = 0L
    val windows = ArrayList<LyricLineWindow>(lines.size)
    lines.forEachIndexed { idx, _ ->
        val scaled = if (idx == lines.lastIndex) {
            (targetTotal - cursor).coerceAtLeast(800L)
        } else {
            (rawDurations[idx] * scale).roundToInt().toLong().coerceAtLeast(800L)
        }
        windows.add(LyricLineWindow(startMs = cursor, endMs = cursor + scaled))
        cursor += scaled
    }
    return LyricVideoTimeline(windows = windows, totalDurationMs = cursor.coerceAtLeast(1_000L))
}

internal fun computeLineEmphasis(
    lineIndex: Int,
    timeMs: Long,
    timeline: LyricVideoTimeline,
): Float {
    val win = timeline.windows.getOrNull(lineIndex) ?: return 1f
    val total = timeline.totalDurationMs.coerceAtLeast(1L)
    val t = ((timeMs % total) + total) % total
    val fadeMs = minOf(260L, (win.endMs - win.startMs) / 3L).coerceAtLeast(80L)

    if (timeline.windows.size == 1) {
        val phase = t.toFloat() / total.toFloat()
        return 0.72f + 0.28f * sin(phase * PI.toFloat())
    }

    return when {
        t < win.startMs - fadeMs -> 0f
        t < win.startMs -> smoothStep(((t - (win.startMs - fadeMs)).toFloat() / fadeMs).coerceIn(0f, 1f))
        t <= win.endMs - fadeMs -> 1f
        t <= win.endMs -> 1f - smoothStep(((t - (win.endMs - fadeMs)).toFloat() / fadeMs).coerceIn(0f, 1f))
        else -> 0f
    }
}

private fun smoothStep(x: Float): Float {
    val t = x.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal data class LyricShareRenderRequest(
    val trackTitle: String,
    val artistName: String,
    val artwork: Bitmap?,
    val lines: List<LyricShareLineItem>,
    val style: LyricShareStyle,
    val isStoryFormat: Boolean,
    val showSonataLogo: Boolean,
    val palette: LyricShareCardPalette,
    val customTypeface: Typeface? = null,
)

internal fun drawLyricShareCardToCanvas(
    canvas: Canvas,
    width: Int,
    height: Int,
    request: LyricShareRenderRequest,
    timeline: LyricVideoTimeline,
    timeMs: Long,
    isAnimatedVideo: Boolean,
) {
    val w = width.toFloat()
    val h = height.toFloat()
    val phase = if (isAnimatedVideo && timeline.totalDurationMs > 0L) {
        ((timeMs % timeline.totalDurationMs).toFloat() / timeline.totalDurationMs.toFloat()) * (2f * PI.toFloat())
    } else {
        0f
    }

    // 1. Style backdrop
    when (request.style) {
        LyricShareStyle.GRADIENT -> {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f,
                    0f,
                    0f,
                    h,
                    intArrayOf(
                        request.palette.gradientTop.toArgb(),
                        request.palette.gradientMid.toArgb(),
                        request.palette.gradientBottom.toArgb(),
                    ),
                    floatArrayOf(0f, 0.46f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            val driftX = sin(phase) * w * 0.045f
            val driftY = cos(phase) * h * 0.030f
            drawRadialGlow(
                canvas = canvas,
                cx = w * 0.50f + driftX,
                cy = h * 0.34f + driftY,
                radius = w * 0.72f,
                color = request.palette.glowPrimary,
                alpha = 0.52f,
            )
            drawRadialGlow(
                canvas = canvas,
                cx = w * 0.82f - driftX * 0.8f,
                cy = h * 0.78f - driftY * 0.7f,
                radius = w * 0.56f,
                color = request.palette.glowSecondary,
                alpha = 0.34f,
            )
        }
        LyricShareStyle.AMBIENT -> {
            canvas.drawColor(request.palette.ambientBgBase.toArgb())
            val driftA = sin(phase) * w * 0.06f
            val driftB = cos(phase) * h * 0.04f
            drawRadialGlow(
                canvas = canvas,
                cx = w * 0.24f + driftA,
                cy = h * 0.24f + driftB,
                radius = w * 0.85f,
                color = request.palette.ambientBlobA,
                alpha = 0.68f,
            )
            drawRadialGlow(
                canvas = canvas,
                cx = w * 0.80f - driftA,
                cy = h * 0.64f - driftB,
                radius = w * 0.80f,
                color = request.palette.ambientBlobB,
                alpha = 0.58f,
            )
            // Subtle dark scrim so white lyric typography remains effortless to read
            canvas.drawRect(
                0f,
                0f,
                w,
                h,
                Paint().apply { color = Color.Black.copy(alpha = 0.24f).toArgb() },
            )
        }
        LyricShareStyle.CLASSIC -> {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f,
                    0f,
                    w,
                    h,
                    intArrayOf(
                        request.palette.classicAccentSheen.toArgb(),
                        request.palette.classicCardBg.toArgb(),
                    ),
                    null,
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(0f, 0f, w, h, bgPaint)
            if (isAnimatedVideo) {
                val drift = sin(phase) * w * 0.05f
                drawRadialGlow(
                    canvas = canvas,
                    cx = w * 0.5f + drift,
                    cy = h * 0.42f,
                    radius = w * 0.78f,
                    color = Color.White,
                    alpha = 0.07f,
                )
            }
        }
    }

    // 2. Layout geometry proportional to width & height
    val padX = w * 0.088f
    val topMargin = if (request.isStoryFormat) h * 0.115f else h * 0.085f
    val footerHeight = w * 0.135f
    val bottomMargin = if (request.isStoryFormat) h * 0.085f else h * 0.072f
    val footerTop = h - bottomMargin - footerHeight
    val lyricTop = topMargin + (if (request.style == LyricShareStyle.AMBIENT) w * 0.065f else 0f)
    val lyricMaxHeight = (footerTop - lyricTop - w * 0.065f).coerceAtLeast(h * 0.30f)
    val textWidth = (w - padX * 2f).roundToInt().coerceAtLeast(200)

    // Subtle open quote glyph for Ambient style
    if (request.style == LyricShareStyle.AMBIENT) {
        val quotePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.White.copy(alpha = 0.32f).toArgb()
            textSize = w * 0.095f
            typeface = Typeface.create(request.customTypeface ?: Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText("“", padX - w * 0.008f, topMargin + w * 0.042f, quotePaint)
    }

    // 3. Measure & auto-fit lyrics inside lyricMaxHeight
    val baseFontPx = when {
        request.lines.size <= 2 -> w * 0.068f
        request.lines.size <= 4 -> w * 0.056f
        else -> w * 0.048f
    }
    val baseGapPx = w * 0.026f
    val typeface = Typeface.create(request.customTypeface ?: Typeface.DEFAULT, Typeface.BOLD)

    var fontScale = 1.0f
    var layouts: List<StaticLayout>
    var lineGap: Float
    var totalLyricsHeight: Float
    while (true) {
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = baseFontPx * fontScale
            this.typeface = typeface
        }
        lineGap = baseGapPx * fontScale
        layouts = request.lines.map { item ->
            StaticLayout.Builder
                .obtain(item.text, 0, item.text.length, textPaint, textWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.08f)
                .build()
        }
        totalLyricsHeight = layouts.sumOf { it.height }.toFloat() +
            (layouts.size - 1).coerceAtLeast(0) * lineGap
        if (totalLyricsHeight <= lyricMaxHeight || fontScale <= 0.56f) {
            break
        }
        fontScale -= 0.06f
    }

    // Center the lyrics block vertically inside the available lyric zone
    var cursorY = lyricTop + ((lyricMaxHeight - totalLyricsHeight) / 2f).coerceAtLeast(0f)
    val fontSize = baseFontPx * fontScale

    layouts.forEachIndexed { idx, _ ->
        val item = request.lines[idx]
        val emphasis = if (isAnimatedVideo) {
            computeLineEmphasis(idx, timeMs, timeline)
        } else {
            1f
        }
        val inactiveAlpha = when (request.style) {
            LyricShareStyle.GRADIENT -> 0.42f
            LyricShareStyle.AMBIENT -> 0.38f
            LyricShareStyle.CLASSIC -> 0.48f
        }
        val lineAlpha = if (isAnimatedVideo) {
            inactiveAlpha + (1f - inactiveAlpha) * emphasis
        } else {
            0.97f
        }

        val linePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.White.copy(alpha = lineAlpha).toArgb()
            textSize = fontSize
            this.typeface = typeface
            if (isAnimatedVideo && emphasis > 0.25f) {
                setShadowLayer(
                    w * 0.018f * emphasis,
                    0f,
                    0f,
                    Color.White.copy(alpha = 0.28f * emphasis).toArgb(),
                )
            }
        }
        val lineLayout = StaticLayout.Builder
            .obtain(item.text, 0, item.text.length, linePaint, textWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.08f)
            .build()

        val scale = if (isAnimatedVideo) 0.985f + 0.025f * emphasis else 1f
        canvas.save()
        canvas.translate(padX, cursorY)
        canvas.scale(scale, scale, 0f, lineLayout.height / 2f)
        lineLayout.draw(canvas)
        canvas.restore()

        cursorY += lineLayout.height + lineGap
    }

    // 4. Bottom track badge (cover + title + artist) + optional Sonata watermark
    drawBottomTrackBadge(
        canvas = canvas,
        padX = padX,
        cardWidth = w,
        footerTop = footerTop,
        footerHeight = footerHeight,
        artwork = request.artwork,
        trackTitle = request.trackTitle,
        artistName = request.artistName,
        showSonataLogo = request.showSonataLogo,
        style = request.style,
    )
}

private fun drawRadialGlow(
    canvas: Canvas,
    cx: Float,
    cy: Float,
    radius: Float,
    color: Color,
    alpha: Float,
) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            cx,
            cy,
            radius.coerceAtLeast(1f),
            intArrayOf(
                color.copy(alpha = alpha).toArgb(),
                color.copy(alpha = 0f).toArgb(),
            ),
            null,
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawCircle(cx, cy, radius, paint)
}

private fun drawBottomTrackBadge(
    canvas: Canvas,
    padX: Float,
    cardWidth: Float,
    footerTop: Float,
    footerHeight: Float,
    artwork: Bitmap?,
    trackTitle: String,
    artistName: String,
    showSonataLogo: Boolean,
    style: LyricShareStyle,
) {
    val coverSize = footerHeight * 0.88f
    val coverTop = footerTop + (footerHeight - coverSize) / 2f
    val coverRect = RectF(padX, coverTop, padX + coverSize, coverTop + coverSize)
    val coverCorner = coverSize * 0.16f

    // Subtle divider hairline for Gradient & Ambient styles
    if (style != LyricShareStyle.CLASSIC) {
        val dividerY = footerTop - cardWidth * 0.028f
        canvas.drawLine(
            padX,
            dividerY,
            cardWidth - padX,
            dividerY,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.White.copy(alpha = 0.14f).toArgb()
                strokeWidth = 1.5f
            },
        )
    }

    drawBitmapRounded(canvas, artwork, coverRect, coverCorner)
    canvas.drawRoundRect(
        coverRect,
        coverCorner,
        coverCorner,
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.White.copy(alpha = 0.28f).toArgb()
        },
    )

    val logoReserve = if (showSonataLogo) cardWidth * 0.24f else 0f
    val textLeft = coverRect.right + cardWidth * 0.028f
    val textMaxW = (cardWidth - padX - logoReserve - textLeft).roundToInt().coerceAtLeast(80)

    val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.White.toArgb()
        textSize = cardWidth * 0.036f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.White.copy(alpha = 0.76f).toArgb()
        textSize = cardWidth * 0.029f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }

    val truncatedTitle = android.text.TextUtils.ellipsize(
        trackTitle,
        titlePaint,
        textMaxW.toFloat(),
        android.text.TextUtils.TruncateAt.END,
    ).toString()
    val truncatedArtist = android.text.TextUtils.ellipsize(
        artistName,
        artistPaint,
        textMaxW.toFloat(),
        android.text.TextUtils.TruncateAt.END,
    ).toString()

    val centerY = footerTop + footerHeight / 2f
    val titleFm = titlePaint.fontMetrics
    val artistFm = artistPaint.fontMetrics
    val titleH = titleFm.descent - titleFm.ascent
    val artistH = artistFm.descent - artistFm.ascent
    val textGap = cardWidth * 0.008f
    val blockH = if (truncatedArtist.isNotBlank()) titleH + textGap + artistH else titleH
    val blockTop = centerY - blockH / 2f

    canvas.drawText(truncatedTitle, textLeft, blockTop - titleFm.ascent, titlePaint)
    if (truncatedArtist.isNotBlank()) {
        canvas.drawText(
            truncatedArtist,
            textLeft,
            blockTop + titleH + textGap - artistFm.ascent,
            artistPaint,
        )
    }

    if (showSonataLogo) {
        drawSonataWatermark(
            canvas = canvas,
            rightX = cardWidth - padX,
            centerY = centerY,
            cardWidth = cardWidth,
        )
    }
}

private fun drawSonataWatermark(
    canvas: Canvas,
    rightX: Float,
    centerY: Float,
    cardWidth: Float,
) {
    val word = "Sonata"
    val markPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.White.copy(alpha = 0.76f).toArgb()
        textSize = cardWidth * 0.030f
        letterSpacing = 0.03f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    val wordW = markPaint.measureText(word)
    val wordX = rightX - wordW
    val fm = markPaint.fontMetrics
    val baselineY = centerY - (fm.ascent + fm.descent) / 2f
    canvas.drawText(word, wordX, baselineY, markPaint)

    val moonSize = cardWidth * 0.028f
    val moonLeft = wordX - moonSize - cardWidth * 0.010f
    val r = moonSize / 2f
    val moonPath = AndroidPath().apply {
        addCircle(moonLeft + r, centerY, r, AndroidPath.Direction.CW)
        val cutout = AndroidPath().apply {
            addCircle(moonLeft + r * 1.42f, centerY - r * 0.24f, r * 0.82f, AndroidPath.Direction.CW)
        }
        op(cutout, AndroidPath.Op.DIFFERENCE)
    }
    canvas.drawPath(
        moonPath,
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.White.copy(alpha = 0.76f).toArgb() },
    )
}

private fun drawBitmapRounded(
    canvas: Canvas,
    source: Bitmap?,
    dest: RectF,
    cornerRadius: Float,
) {
    if (source == null || source.isRecycled) {
        canvas.drawRoundRect(
            dest,
            cornerRadius,
            cornerRadius,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.White.copy(alpha = 0.16f).toArgb() },
        )
        return
    }
    val softwareSource = if (source.config == Bitmap.Config.HARDWARE) {
        source.copy(Bitmap.Config.ARGB_8888, false) ?: source
    } else {
        source
    }
    val targetW = dest.width().roundToInt().coerceAtLeast(1)
    val targetH = dest.height().roundToInt().coerceAtLeast(1)
    val cropped = if (softwareSource.width == targetW && softwareSource.height == targetH) {
        softwareSource
    } else {
        val scale = maxOf(targetW.toFloat() / softwareSource.width, targetH.toFloat() / softwareSource.height)
        val scaledW = (softwareSource.width * scale).roundToInt().coerceAtLeast(1)
        val scaledH = (softwareSource.height * scale).roundToInt().coerceAtLeast(1)
        val resized = Bitmap.createScaledBitmap(softwareSource, scaledW, scaledH, true)
        val x = ((scaledW - targetW) / 2).coerceAtLeast(0)
        val y = ((scaledH - targetH) / 2).coerceAtLeast(0)
        val out = Bitmap.createBitmap(
            resized,
            x,
            y,
            targetW.coerceAtMost(resized.width - x),
            targetH.coerceAtMost(resized.height - y),
        )
        if (resized !== softwareSource && resized !== out) {
            resized.recycle()
        }
        out
    }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        shader = BitmapShader(cropped, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply { setTranslate(dest.left, dest.top) })
        }
    }
    canvas.drawRoundRect(dest, cornerRadius, cornerRadius, paint)
    if (cropped !== source && cropped !== softwareSource) {
        cropped.recycle()
    }
    if (softwareSource !== source) {
        softwareSource.recycle()
    }
}

private fun prepareCoverArtForVideo(source: Bitmap?, cardWidth: Int): Bitmap? {
    if (source == null || source.isRecycled) return null
    val software = if (source.config == Bitmap.Config.HARDWARE) {
        source.copy(Bitmap.Config.ARGB_8888, false) ?: return null
    } else {
        source
    }
    val footerH = cardWidth * 0.135f
    val coverPx = (footerH * 0.88f).roundToInt().coerceAtLeast(1)
    val scale = maxOf(coverPx.toFloat() / software.width, coverPx.toFloat() / software.height)
    val scaledW = (software.width * scale).roundToInt().coerceAtLeast(1)
    val scaledH = (software.height * scale).roundToInt().coerceAtLeast(1)
    val resized = Bitmap.createScaledBitmap(software, scaledW, scaledH, true)
    val x = ((scaledW - coverPx) / 2).coerceAtLeast(0)
    val y = ((scaledH - coverPx) / 2).coerceAtLeast(0)
    val cropped = Bitmap.createBitmap(
        resized,
        x,
        y,
        coverPx.coerceAtMost(resized.width - x),
        coverPx.coerceAtMost(resized.height - y),
    )
    if (resized !== software && resized !== cropped) resized.recycle()
    if (software !== source) software.recycle()
    return cropped
}

internal object LyricVideoExporter {
    private const val VIDEO_FPS = 30
    private const val VIDEO_BIT_RATE = 4_200_000
    private const val TIMEOUT_USEC = 10_000L

    private fun imageSize(isStory: Boolean): Pair<Int, Int> =
        if (isStory) 1080 to 1920 else 1080 to 1350

    private fun videoSize(isStory: Boolean): Pair<Int, Int> =
        if (isStory) 720 to 1280 else 768 to 960

    fun renderStaticBitmap(request: LyricShareRenderRequest): Bitmap {
        val (w, h) = imageSize(request.isStoryFormat)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val timeline = buildLyricVideoTimeline(request.lines)
        drawLyricShareCardToCanvas(
            canvas = canvas,
            width = w,
            height = h,
            request = request,
            timeline = timeline,
            timeMs = 0L,
            isAnimatedVideo = false,
        )
        return out
    }

    suspend fun exportPngToCache(
        context: Context,
        request: LyricShareRenderRequest,
    ): Uri? = withContext(Dispatchers.IO) {
        runCatching {
            val bitmap = renderStaticBitmap(request)
            try {
                val dir = File(context.cacheDir, "share_cards").apply { mkdirs() }
                val safeName = sanitizeFilename(request.trackTitle)
                val outFile = File(dir, "Sonata_Lyrics_$safeName.png")
                FileOutputStream(outFile).use { fos ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
                }
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            } finally {
                bitmap.recycle()
            }
        }.getOrNull()
    }

    suspend fun savePngToGallery(
        context: Context,
        request: LyricShareRenderRequest,
    ): Boolean = withContext(Dispatchers.IO) {
        val bitmap = renderStaticBitmap(request)
        try {
            val safeName = sanitizeFilename(request.trackTitle)
            val displayName = "Sonata_Lyrics_${safeName}_${System.currentTimeMillis() / 1000L}.png"
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Sonata")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return@withContext false
            val wrote = runCatching {
                resolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                } ?: false
            }.getOrDefault(false)
            if (!wrote) {
                dev.sonata.android.data.runCatchingUnit { resolver.delete(uri, null, null) }
                return@withContext false
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (_: Throwable) {
            false
        } finally {
            bitmap.recycle()
        }
    }

    suspend fun exportMp4ToCache(
        context: Context,
        request: LyricShareRenderRequest,
        onProgress: (Float) -> Unit = {},
    ): Uri? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "share_cards").apply { mkdirs() }
            val safeName = sanitizeFilename(request.trackTitle)
            val outFile = File(dir, "Sonata_Lyrics_$safeName.mp4")
            if (outFile.exists()) outFile.delete()
            val ok = encodeMp4File(outFile, request, onProgress)
            if (!ok || !outFile.exists() || outFile.length() == 0L) {
                outFile.delete()
                return@runCatching null
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        }.getOrNull()
    }

    suspend fun saveMp4ToGallery(
        context: Context,
        request: LyricShareRenderRequest,
        onProgress: (Float) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        val tempFile = File(
            File(context.cacheDir, "share_cards").apply { mkdirs() },
            "temp_lyric_export_${System.currentTimeMillis()}.mp4",
        )
        try {
            val encoded = encodeMp4File(tempFile, request, onProgress)
            if (!encoded || !tempFile.exists() || tempFile.length() == 0L) {
                return@withContext false
            }
            val safeName = sanitizeFilename(request.trackTitle)
            val displayName = "Sonata_Lyrics_${safeName}_${System.currentTimeMillis() / 1000L}.mp4"
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Sonata")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return@withContext false
            val copied = runCatching {
                resolver.openOutputStream(uri)?.use { out ->
                    tempFile.inputStream().use { input -> input.copyTo(out) }
                } != null
            }.getOrDefault(false)
            if (!copied) {
                dev.sonata.android.data.runCatchingUnit { resolver.delete(uri, null, null) }
                return@withContext false
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (_: Throwable) {
            false
        } finally {
            tempFile.delete()
        }
    }

    private suspend fun encodeMp4File(
        outFile: File,
        request: LyricShareRenderRequest,
        onProgress: (Float) -> Unit,
    ): Boolean {
        val (width, height) = videoSize(request.isStoryFormat)
        val timeline = buildLyricVideoTimeline(request.lines)
        val frameCount = ((timeline.totalDurationMs * VIDEO_FPS) / 1_000L)
            .toInt()
            .coerceIn(60, 360)

        // Primary path: Surface + EGL14 with exact eglPresentationTimeANDROID timestamps
        val eglOk = runCatching {
            encodeWithEglSurface(outFile, width, height, frameCount, timeline, request, onProgress)
        }.getOrDefault(false)
        if (eglOk && outFile.exists() && outFile.length() > 0L) {
            return true
        }
        outFile.delete()

        // Fallback path: YUV420Flexible software buffer input
        return runCatching {
            encodeWithYuvBuffers(outFile, width, height, frameCount, timeline, request, onProgress)
        }.getOrDefault(false)
    }

    private suspend fun encodeWithEglSurface(
        outFile: File,
        width: Int,
        height: Int,
        frameCount: Int,
        timeline: LyricVideoTimeline,
        request: LyricShareRenderRequest,
        onProgress: (Float) -> Unit,
    ): Boolean {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var inputSurface: Surface? = null
        var eglBridge: EglBitmapBlitter? = null
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var trackIndex = -1
        val frameBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val frameCanvas = Canvas(frameBitmap)
        val bufferInfo = MediaCodec.BufferInfo()

        val cachedCover = prepareCoverArtForVideo(request.artwork, width)
        val renderRequest = if (cachedCover != null) request.copy(artwork = cachedCover) else request

        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            eglBridge = EglBitmapBlitter(inputSurface, width, height)
            codec.start()

            fun drain(endOfStream: Boolean) {
                if (endOfStream) {
                    codec.signalEndOfInputStream()
                }
                var eosRetries = 0
                while (true) {
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_USEC)
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream || ++eosRetries > 250) break
                        }
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackIndex = muxer.addTrack(codec.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outIndex >= 0 -> {
                            eosRetries = 0
                            val encodedData = codec.getOutputBuffer(outIndex)
                            if (encodedData != null && bufferInfo.size > 0 &&
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted
                            ) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break
                            }
                        }
                    }
                }
            }

            for (frameIdx in 0 until frameCount) {
                currentCoroutineContext().ensureActive()
                val timeMs = (frameIdx.toLong() * 1_000L) / VIDEO_FPS
                drawLyricShareCardToCanvas(
                    canvas = frameCanvas,
                    width = width,
                    height = height,
                    request = renderRequest,
                    timeline = timeline,
                    timeMs = timeMs,
                    isAnimatedVideo = true,
                )
                val ptsNs = (frameIdx.toLong() * 1_000_000_000L) / VIDEO_FPS
                eglBridge.drawBitmapAndSwap(frameBitmap, ptsNs)
                drain(endOfStream = false)
                onProgress((frameIdx + 1).toFloat() / frameCount.toFloat())
            }
            drain(endOfStream = true)
            return muxerStarted
        } finally {
            dev.sonata.android.data.runCatchingUnit { eglBridge?.release() }
            dev.sonata.android.data.runCatchingUnit { inputSurface?.release() }
            dev.sonata.android.data.runCatchingUnit { codec.stop() }
            dev.sonata.android.data.runCatchingUnit { codec.release() }
            if (muxerStarted) {
                dev.sonata.android.data.runCatchingUnit { muxer.stop() }
            }
            dev.sonata.android.data.runCatchingUnit { muxer.release() }
            cachedCover?.recycle()
            frameBitmap.recycle()
        }
    }

    private suspend fun encodeWithYuvBuffers(
        outFile: File,
        width: Int,
        height: Int,
        frameCount: Int,
        timeline: LyricVideoTimeline,
        request: LyricShareRenderRequest,
        onProgress: (Float) -> Unit,
    ): Boolean {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var trackIndex = -1
        val frameBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val frameCanvas = Canvas(frameBitmap)
        val argbPixels = IntArray(width * height)
        val bufferInfo = MediaCodec.BufferInfo()

        val cachedCover = prepareCoverArtForVideo(request.artwork, width)
        val renderRequest = if (cachedCover != null) request.copy(artwork = cachedCover) else request

        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            var inputDone = false
            var outputDone = false
            var frameIdx = 0
            var idleCycles = 0

            while (!outputDone && idleCycles < 500) {
                currentCoroutineContext().ensureActive()
                var madeProgress = false
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_USEC)
                    if (inIdx >= 0) {
                        madeProgress = true
                        if (frameIdx >= frameCount) {
                            codec.queueInputBuffer(
                                inIdx,
                                0,
                                0,
                                (frameIdx.toLong() * 1_000_000L) / VIDEO_FPS,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            val timeMs = (frameIdx.toLong() * 1_000L) / VIDEO_FPS
                            drawLyricShareCardToCanvas(
                                canvas = frameCanvas,
                                width = width,
                                height = height,
                                request = renderRequest,
                                timeline = timeline,
                                timeMs = timeMs,
                                isAnimatedVideo = true,
                            )
                            val inputImage = codec.getInputImage(inIdx)
                            if (inputImage != null) {
                                frameBitmap.getPixels(argbPixels, 0, width, 0, 0, width, height)
                                fillYuv420Image(inputImage, argbPixels, width, height)
                            }
                            val bufSize = codec.getInputBuffer(inIdx)?.capacity() ?: (width * height * 3 / 2)
                            val ptsUs = (frameIdx.toLong() * 1_000_000L) / VIDEO_FPS
                            codec.queueInputBuffer(inIdx, 0, bufSize, ptsUs, 0)
                            frameIdx++
                            onProgress(frameIdx.toFloat() / frameCount.toFloat())
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_USEC)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        madeProgress = true
                        if (!muxerStarted) {
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIdx >= 0 -> {
                        madeProgress = true
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                            muxerStarted
                        ) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
                idleCycles = if (madeProgress) 0 else idleCycles + 1
            }
            return muxerStarted && outputDone
        } finally {
            dev.sonata.android.data.runCatchingUnit { codec.stop() }
            dev.sonata.android.data.runCatchingUnit { codec.release() }
            if (muxerStarted) {
                dev.sonata.android.data.runCatchingUnit { muxer.stop() }
            }
            dev.sonata.android.data.runCatchingUnit { muxer.release() }
            cachedCover?.recycle()
            frameBitmap.recycle()
        }
    }

    private fun fillYuv420Image(image: Image, argb: IntArray, width: Int, height: Int) {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        for (j in 0 until height) {
            val yRowOffset = j * yRowStride
            val uvRow = j shr 1
            val uRowOffset = uvRow * uRowStride
            val vRowOffset = uvRow * vRowStride
            for (i in 0 until width) {
                val px = argb[j * width + i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yBuf.put(yRowOffset + i * yPixelStride, y.coerceIn(0, 255).toByte())
                if ((j and 1) == 0 && (i and 1) == 0) {
                    val uvCol = i shr 1
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    uBuf.put(uRowOffset + uvCol * uPixelStride, u.coerceIn(0, 255).toByte())
                    vBuf.put(vRowOffset + uvCol * vPixelStride, v.coerceIn(0, 255).toByte())
                }
            }
        }
    }

    private fun sanitizeFilename(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(36).ifBlank { "track" }
}

/**
 * Minimal GLES20 + EGL14 surface bridge that uploads each rendered ARGB Bitmap frame
 * into an H.264 MediaCodec input surface with deterministic nanosecond timestamps.
 */
private class EglBitmapBlitter(
    surface: Surface,
    private val width: Int,
    private val height: Int,
) {
    private val eglDisplay: EGLDisplay
    private val eglContext: EGLContext
    private val eglSurface: EGLSurface
    private val programId: Int
    private val textureId: Int
    private val positionHandle: Int
    private val texCoordHandle: Int
    private val texSamplerHandle: Int
    private val vertexBuffer = ByteBuffer.allocateDirect(VERTEX_DATA.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(VERTEX_DATA)
            position(0)
        }
    private val texCoordBuffer = ByteBuffer.allocateDirect(TEX_COORD_DATA.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(TEX_COORD_DATA)
            position(0)
        }
    private var textureInitialized = false

    init {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        require(eglDisplay !== EGL14.EGL_NO_DISPLAY) { "Unable to obtain EGL14 display" }
        val version = IntArray(2)
        require(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "Unable to initialize EGL14" }

        val config = chooseEglConfig(eglDisplay)
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        require(eglContext !== EGL14.EGL_NO_CONTEXT) { "Unable to create EGL14 context" }

        eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            config,
            surface,
            intArrayOf(EGL14.EGL_NONE),
            0,
        )
        require(eglSurface !== EGL14.EGL_NO_SURFACE) { "Unable to create EGL14 window surface" }
        require(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "Unable to make EGL14 context current"
        }

        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER_SRC)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_SRC)
        programId = GLES20.glCreateProgram().also { prog ->
            GLES20.glAttachShader(prog, vertexShader)
            GLES20.glAttachShader(prog, fragmentShader)
            GLES20.glLinkProgram(prog)
            GLES20.glDeleteShader(vertexShader)
            GLES20.glDeleteShader(fragmentShader)
        }
        positionHandle = GLES20.glGetAttribLocation(programId, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(programId, "aTexCoord")
        texSamplerHandle = GLES20.glGetUniformLocation(programId, "uTexture")

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        textureId = texIds[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    fun drawBitmapAndSwap(bitmap: Bitmap, ptsNs: Long) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        if (!textureInitialized) {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            textureInitialized = true
        } else {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        }
        GLES20.glUniform1i(texSamplerHandle, 0)

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        texCoordBuffer.position(0)
        GLES20.glEnableVertexAttribArray(texCoordHandle)
        GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(texCoordHandle)

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    fun release() {
        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
        GLES20.glDeleteProgram(programId)
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(eglDisplay, eglSurface)
        EGL14.eglDestroyContext(eglDisplay, eglContext)
        EGL14.eglTerminate(eglDisplay)
    }

    private fun chooseEglConfig(display: EGLDisplay): EGLConfig {
        val withRecordable = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (EGL14.eglChooseConfig(display, withRecordable, 0, configs, 0, 1, numConfigs, 0) &&
            numConfigs[0] > 0 && configs[0] != null
        ) {
            return configs[0]!!
        }
        val fallback = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE,
        )
        require(
            EGL14.eglChooseConfig(display, fallback, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null,
        ) { "Unable to choose EGL14 config" }
        return configs[0]!!
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private val VERTEX_DATA = floatArrayOf(
            -1f, 1f,
            -1f, -1f,
            1f, 1f,
            1f, -1f,
        )
        private val TEX_COORD_DATA = floatArrayOf(
            0f, 0f,
            0f, 1f,
            1f, 0f,
            1f, 1f,
        )
        private const val VERTEX_SHADER_SRC = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """
        private const val FRAGMENT_SHADER_SRC = """
            precision mediump float;
            uniform sampler2D uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
