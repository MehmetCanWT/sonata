package dev.sonata.android.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.ContextCompat
import dev.sonata.android.R
import dev.sonata.android.data.WidgetTheme
import dev.sonata.android.ui.i18n.SonataStrings
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class WidgetControl(val id: Int) {
    PREVIOUS(R.id.widget_btn_prev),
    PLAY(R.id.widget_btn_play_pause),
    NEXT(R.id.widget_btn_next),
    LIKE(R.id.widget_btn_like),
    SHARE(R.id.widget_btn_share),
    SHUFFLE(R.id.widget_btn_shuffle),
    REPEAT(R.id.widget_btn_repeat),
}

/** Pure-Kotlin rectangle for deterministic layout math across JVM unit tests and Android runtime. */
internal data class WidgetRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    fun offset(dx: Float, dy: Float): WidgetRect =
        WidgetRect(left + dx, top + dy, right + dx, bottom + dy)

    fun contains(x: Float, y: Float): Boolean =
        x in left..right && y in top..bottom

    fun intersects(other: WidgetRect): Boolean =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top

    fun toRectF(): RectF = RectF(left, top, right, bottom)
}

/** Adaptive geometry filling the launcher host bounds for a widget face. */
internal class WidgetLayout(
    val style: WidgetStyle,
    val scale: Float,
    val width: Float,
    val height: Float,
    val coverBounds: WidgetRect,
    val centers: Map<WidgetControl, Pair<Float, Float>>,
    val lyricsBounds: WidgetRect = WidgetRect(0f, 0f, 0f, 0f),
    val playButtonHeight: Float = 0f,
    val sideButtonHeight: Float = 0f,
    val waveY: Float = 0f,
    val contentY: Float = 0f,
    val deckOffsetY: Float = 0f,
    val cardHeight: Float = height,
    val infoBarTop: Float = 0f,
    val bottomBarTop: Float = 0f,
) {
    fun hitBounds(control: WidgetControl): WidgetRect {
        val (x, y) = centers.getValue(control)
        return when (style) {
            WidgetStyle.APPLE_CONTROL -> {
                val pad = 6f
                val gap = 6f
                val topSplit = pad + sideButtonHeight + gap / 2f
                val bottomSplit = height - pad - sideButtonHeight - gap / 2f
                when (control) {
                    WidgetControl.NEXT -> WidgetRect(5f, 0f, 66f, topSplit)
                    WidgetControl.PLAY -> WidgetRect(5f, topSplit, 66f, bottomSplit)
                    WidgetControl.PREVIOUS -> WidgetRect(5f, bottomSplit, 66f, height)
                    else -> WidgetRect(5f, 0f, 66f, height)
                }
            }
            WidgetStyle.PORTRAIT_COVER -> {
                val midX = width / 2f
                val likeX = width - 27f
                when (control) {
                    WidgetControl.PLAY -> WidgetRect(midX - 47f, contentY + 214f, midX + 47f, height)
                    WidgetControl.PREVIOUS -> WidgetRect(maxOf(0f, midX - 101f), contentY + 214f, midX - 47f, height)
                    WidgetControl.NEXT -> WidgetRect(midX + 47f, contentY + 214f, minOf(width, midX + 101f), height)
                    WidgetControl.LIKE -> WidgetRect(likeX - 24f, contentY + 145f, width, contentY + 193f)
                    else -> WidgetRect(0f, 0f, width, height)
                }
            }
            WidgetStyle.STACKED_AMBER -> {
                val sameRow = centers.values.filter { abs(it.second - y) <= 2f }.map { it.first }
                val rowLeft = sameRow.filter { it < x }.maxOrNull()?.let { (x + it) / 2f } ?: 0f
                val rowRight = sameRow.filter { it > x }.minOrNull()?.let { (x + it) / 2f } ?: width
                val otherRows = centers.values.filter { abs(it.second - y) > 2f }.map { it.second }
                val rowTop = otherRows.filter { it < y }.maxOrNull()?.let { (y + it) / 2f } ?: 0f
                val rowBottom = otherRows.filter { it > y }.minOrNull()?.let { (y + it) / 2f } ?: height
                val halfWidth = 24f / scale
                val halfHeight = minOf(24f / scale, 24f)
                val overlapsCover = coverBounds.top < y && y < coverBounds.bottom
                val minX = if (overlapsCover && x >= coverBounds.centerX) coverBounds.right else 0f
                val maxX = if (overlapsCover && x < coverBounds.centerX) coverBounds.left else width
                val minY = if (coverBounds.bottom <= y && coverBounds.left < rowRight && coverBounds.right > rowLeft) {
                    coverBounds.bottom
                } else 0f
                WidgetRect(
                    maxOf(rowLeft, minX, x - halfWidth),
                    maxOf(rowTop, minY, y - halfHeight),
                    minOf(rowRight, maxX, x + halfWidth),
                    minOf(rowBottom, height, y + halfHeight),
                )
            }
        }
    }
}

/** Shared base coordinates and adaptive layout builder for the launcher and configuration screen. */
internal class WidgetFace(
    val style: WidgetStyle,
    val width: Int,
    val height: Int,
    val coverBounds: RectF,
    val centers: Map<WidgetControl, Pair<Int, Int>>,
) {
    fun layout(widthDp: Float, heightDp: Float): WidgetLayout {
        val targetW = if (widthDp > 0f && heightDp > 0f) widthDp else width.toFloat()
        val targetH = if (widthDp > 0f && heightDp > 0f) heightDp else height.toFloat()
        val scale = minOf(targetW / width, targetH / height)
        val layoutW = targetW / scale
        val layoutH = targetH / scale
        return when (style) {
            WidgetStyle.APPLE_CONTROL -> {
                val pad = 6f
                val gap = 6f
                val avail = layoutH - 24f
                val playH = avail * 57f / 143f
                val sideH = (avail - playH) / 2f
                val nextY = pad + sideH / 2f
                val playY = layoutH / 2f
                val prevY = layoutH - pad - sideH / 2f
                val waveY = layoutH - 29f
                val coverSize = (89f + (layoutH - 168f) * 0.45f)
                    .coerceAtMost(minOf(layoutH - 72f, layoutW - 210f))
                val cover = WidgetRect(layoutW - 16f - coverSize, 16f, layoutW - 16f, 16f + coverSize)
                val lyricsH = (49f + (layoutH - 168f) * 0.16f).coerceIn(49f, 64f)
                val lyricsTop = (56f + (waveY - 22f) - lyricsH) / 2f
                val lyrics = WidgetRect(99f, lyricsTop, cover.left - 8f, lyricsTop + lyricsH)
                WidgetLayout(
                    style = style,
                    scale = scale,
                    width = layoutW,
                    height = layoutH,
                    coverBounds = cover,
                    centers = mapOf(
                        WidgetControl.NEXT to (35f to nextY),
                        WidgetControl.PLAY to (35f to playY),
                        WidgetControl.PREVIOUS to (35f to prevY),
                    ),
                    lyricsBounds = lyrics,
                    playButtonHeight = playH,
                    sideButtonHeight = sideH,
                    waveY = waveY,
                )
            }
            WidgetStyle.PORTRAIT_COVER -> {
                val contentY = layoutH - 274f
                val midX = layoutW / 2f
                val likeX = layoutW - 27f
                WidgetLayout(
                    style = style,
                    scale = scale,
                    width = layoutW,
                    height = layoutH,
                    coverBounds = WidgetRect(0f, 0f, layoutW, contentY + 143f),
                    centers = mapOf(
                        WidgetControl.PREVIOUS to (midX - 71f to contentY + 238f),
                        WidgetControl.PLAY to (midX to contentY + 238f),
                        WidgetControl.NEXT to (midX + 71f to contentY + 238f),
                        WidgetControl.LIKE to (likeX to contentY + 169f),
                    ),
                    contentY = contentY,
                )
            }
            WidgetStyle.STACKED_AMBER -> {
                val deckOffsetY = 12f
                val cardH = layoutH - deckOffsetY
                val bottomBarTop = cardH - 50f
                val infoBarTop = bottomBarTop - 56f
                val heroTop = 34f
                val heroBottom = infoBarTop - 10f
                val coverSize = minOf(90f + (cardH - 240f) * 0.45f, heroBottom - heroTop, layoutW * 0.44f)
                val heroCenterY = (heroTop + heroBottom) / 2f
                val coverCardRect = WidgetRect(
                    11f, heroCenterY - coverSize / 2f,
                    11f + coverSize, heroCenterY + coverSize / 2f,
                )
                val cover = coverCardRect.offset(0f, deckOffsetY)
                val playX = (coverCardRect.right + layoutW - 10f) / 2f
                val step = ((layoutW - 14f - coverCardRect.right) * 0.33f).coerceIn(36f, 52f)
                val transportY = heroCenterY + 1f + deckOffsetY
                val infoCenterY = infoBarTop + 25f + deckOffsetY
                val bottomCenterY = bottomBarTop + 18f + deckOffsetY
                WidgetLayout(
                    style = style,
                    scale = scale,
                    width = layoutW,
                    height = layoutH,
                    coverBounds = cover,
                    centers = mapOf(
                        WidgetControl.PREVIOUS to (playX - step to transportY),
                        WidgetControl.PLAY to (playX to transportY),
                        WidgetControl.NEXT to (playX + step to transportY),
                        WidgetControl.SHARE to (layoutW - 58f to infoCenterY),
                        WidgetControl.LIKE to (layoutW - 27f to infoCenterY),
                        WidgetControl.SHUFFLE to (25f to bottomCenterY),
                        WidgetControl.REPEAT to (layoutW - 25f to bottomCenterY),
                    ),
                    deckOffsetY = deckOffsetY,
                    cardHeight = cardH,
                    infoBarTop = infoBarTop,
                    bottomBarTop = bottomBarTop,
                )
            }
        }
    }

    companion object {
        fun forStyle(style: WidgetStyle): WidgetFace = when (style) {
            WidgetStyle.APPLE_CONTROL -> WidgetFace(style, 360, 168, RectF(255f, 16f, 344f, 105f), mapOf(
                WidgetControl.NEXT to (35 to 27),
                WidgetControl.PLAY to (35 to 84),
                WidgetControl.PREVIOUS to (35 to 141),
            ))
            WidgetStyle.PORTRAIT_COVER -> WidgetFace(style, 216, 274, RectF(0f, 0f, 216f, 143f), mapOf(
                WidgetControl.PREVIOUS to (37 to 238),
                WidgetControl.PLAY to (108 to 238),
                WidgetControl.NEXT to (179 to 238),
                WidgetControl.LIKE to (189 to 169),
            ))
            WidgetStyle.STACKED_AMBER -> WidgetFace(style, 240, 252, RectF(11f, 46f, 101f, 136f), mapOf(
                WidgetControl.PREVIOUS to (124 to 92),
                WidgetControl.PLAY to (165 to 92),
                WidgetControl.NEXT to (207 to 92),
                WidgetControl.SHARE to (182 to 171),
                WidgetControl.LIKE to (213 to 171),
                WidgetControl.SHUFFLE to (25 to 220),
                WidgetControl.REPEAT to (215 to 220),
            ))
        }
    }
}

/** Paints the same cover, typography, and controls for the launcher and configuration screen. */
internal class WidgetFaceRenderer(
    private val context: Context,
    private val config: WidgetInstanceConfig,
    private val snapshot: WidgetPlaybackSnapshot,
    private val artwork: Bitmap?,
    private val dark: Boolean,
    private val strings: SonataStrings,
) {
    private val face = WidgetFace.forStyle(config.style)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val progress = if (snapshot.durationMs > 0) {
        (snapshot.positionMs.toDouble() / snapshot.durationMs).toFloat().coerceIn(0f, 1f)
    } else 0f
    private val title = snapshot.title.ifBlank { strings.widget.widgetEmptyTitle }
    private val artist = if (snapshot.isEmpty) strings.widget.widgetEmptySubtitle
        else snapshot.artist.ifBlank { strings.unknownArtist }
    private val white = Color.WHITE
    private val black = 0xff171717.toInt()
    private val amber = 0xffff921f.toInt()
    private val bodyFont = context.resources.getFont(R.font.sonata_sans_regular)
    private val mediumFont = context.resources.getFont(R.font.sonata_sans_medium)
    private val titleFont = context.resources.getFont(R.font.sonata_sans_semibold)
    private val mutedWhite = 0xffd5d4d0.toInt()
    private lateinit var canvas: Canvas

    private var rasterScale = RENDER_SCALE.toFloat()

    fun render(
        includeLyricText: Boolean = true,
        layout: WidgetLayout? = null,
        maxPixels: Int = 600_000,
    ): Bitmap {
        val activeLayout = layout ?: face.layout(face.width.toFloat(), face.height.toFloat())
        val width = activeLayout.width
        val height = activeLayout.height
        rasterScale = minOf(RENDER_SCALE.toFloat(), sqrt(maxPixels / (width * height)))
        val bitmap = Bitmap.createBitmap(
            (width * rasterScale).roundToInt().coerceAtLeast(1),
            (height * rasterScale).roundToInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        canvas = Canvas(bitmap)
        canvas.scale(bitmap.width / width, bitmap.height / height)
        when (config.style) {
            WidgetStyle.APPLE_CONTROL -> drawWide(activeLayout, includeLyricText)
            WidgetStyle.PORTRAIT_COVER -> drawPortrait(activeLayout)
            WidgetStyle.STACKED_AMBER -> drawAmber(activeLayout)
        }
        return bitmap
    }

    private fun drawWide(layout: WidgetLayout, includeLyricText: Boolean) {
        val outer = RectF(0f, 0f, layout.width, layout.height)
        val panel = RectF(70f, 6f, layout.width - 6f, layout.height - 6f)
        val ink = if (dark) white else black
        val muted = if (dark) 0xffb9b9b9.toInt() else 0xff545454.toInt()
        fill(outer, 25f, if (dark) 0xff101010.toInt() else white)
        gradient(panel, 19f, if (dark) 0xff282828.toInt() else 0xfff6f6f6.toInt(),
            if (dark) 0xff363636.toInt() else 0xffeaeaea.toInt())
        for ((control, center) in layout.centers) {
            val (x, y) = center
            val main = control == WidgetControl.PLAY
            val bright = dark == main
            val btnHeight = if (main) layout.playButtonHeight else layout.sideButtonHeight
            val rect = RectF(7f, y - btnHeight / 2f, 64f, y + btnHeight / 2f)
            gradient(rect, 17f, if (bright) 0xfff8f8f8.toInt() else 0xff242424.toInt(),
                if (bright) 0xffe0e0e0.toInt() else 0xff3b3b3b.toInt())
            val radius = if (main) minOf(22f, btnHeight * 0.32f) else minOf(18f, btnHeight * 0.33f)
            gradient(RectF(x - radius, y - radius, x + radius, y + radius), radius,
                if (bright) 0xffcdcdcd.toInt() else 0xff151515.toInt(),
                if (bright) white else 0xff323232.toInt())
            glyph(layout, control, if (bright) black else white, if (main) 21f else 15f)
        }
        cover(layout.coverBounds.toRectF(), 13f)
        val headerWidth = (layout.coverBounds.left - 93f).coerceAtLeast(80f)
        label(title, 83f, 19f, headerWidth, 12f, ink, titleFont, minSize = 11f)
        label(artist, 83f, 36f, headerWidth, 9.5f, muted, mediumFont)
        if (snapshot.previousLyric.isNotBlank() || snapshot.lyricLine.isNotBlank() || snapshot.nextLyric.isNotBlank()) {
            val lyricsRect = layout.lyricsBounds
            icon(R.drawable.ic_widget_lyrics, 89f, lyricsRect.centerY, 11f, muted)
            if (includeLyricText) {
                val rowStep = lyricsRect.height / 3f
                label(snapshot.previousLyric, lyricsRect.left, lyricsRect.top + rowStep * 0.5f,
                    lyricsRect.width, 9f, muted, centeredVertically = true)
                label(snapshot.lyricLine, lyricsRect.left, lyricsRect.top + rowStep * 1.5f,
                    lyricsRect.width, 11f, ink, titleFont, centeredVertically = true)
                label(snapshot.nextLyric, lyricsRect.left, lyricsRect.top + rowStep * 2.5f,
                    lyricsRect.width, 9f, muted, centeredVertically = true)
            }
        }
        val elapsed = time(snapshot.positionMs)
        val duration = totalTime()
        val elapsedWidth = measureLabel(elapsed, 9f, mediumFont)
        val durationWidth = measureLabel(duration, 9f, mediumFont)
        label(elapsed, 83f, layout.waveY, elapsedWidth + 2f, 9f, ink, mediumFont, centeredVertically = true)
        val durationLeft = layout.width - 16f - durationWidth - 2f
        label(duration, durationLeft, layout.waveY, durationWidth + 2f, 9f, muted, mediumFont,
            end = true, centeredVertically = true)
        waveform(83f + elapsedWidth + 10f, durationLeft - 8f, layout.waveY, 24f, ink)
    }

    private fun drawPortrait(layout: WidgetLayout) {
        val width = layout.width
        val height = layout.height
        val contentY = layout.contentY
        val pad = 21f
        val midX = width / 2f
        val likeX = width - 27f
        val rect = RectF(0f, 0f, width, height)
        clipped(rect, 35f) {
            gradient(rect, 0f, 0xff33494a.toInt(), 0xff101414.toInt())
            if (artwork != null) cover(rect, 0f)
            val scrimStart = (contentY / height).coerceIn(0f, 0.7f)
            paint.shader = LinearGradient(
                0f, 0f, 0f, height,
                intArrayOf(0x59071010, 0x24071010, 0xcd080c0c.toInt(), 0xfa0b0e0e.toInt()),
                floatArrayOf(0f, scrimStart + (1f - scrimStart) * 0.38f, scrimStart + (1f - scrimStart) * 0.77f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(rect, paint)
            paint.shader = null
            if (artwork == null) icon(R.drawable.ic_sonata_moon, midX, 88f + contentY / 2f, 48f, 0x88ffffff.toInt())
            for (i in 0..18) {
                val x = width - 59f + i * 2f
                val h = waveHeight(i) * 16f
                line(x, 32f - h / 2f, x, 32f + h / 2f, 1f, mutedWhite)
            }
            val textWidthMax = (likeX - 18f - pad).coerceAtLeast(100f)
            label(artist, pad, contentY + 148f, textWidthMax, 10f, mutedWhite, mediumFont)
            label(title, pad, contentY + 165f, textWidthMax, 12.5f, white, titleFont, minSize = 11f)
            glyph(layout, WidgetControl.LIKE, white, 14f)
            progressBar(pad, width - pad, contentY + 195f, 2f)
            label(time(snapshot.positionMs), pad, contentY + 209f, 62f, 9.5f, mutedWhite, mediumFont,
                centeredVertically = true)
            label(totalTime(), width - pad - 62f, contentY + 209f, 62f, 9.5f, mutedWhite, mediumFont,
                end = true, centeredVertically = true)
            fill(RectF(midX - 46f, contentY + 221f, midX + 46f, contentY + 255f), 17f, 0x42ffffff)
            glyph(layout, WidgetControl.PREVIOUS, white, 14f)
            glyph(layout, WidgetControl.NEXT, white, 14f)
            val playText = playLabel()
            val playTextWidth = measureLabel(playText, 11f, titleFont).coerceAtMost(67f)
            val start = midX - (playTextWidth + 18f) / 2f
            playbackIcon(start + 6f, contentY + 238f, white, 14f)
            label(playText, start + 18f, contentY + 238f, playTextWidth + 2f, 11f, white, titleFont,
                centeredVertically = true)
        }
    }

    private fun drawAmber(layout: WidgetLayout) {
        val cardW = layout.width
        val cardH = layout.cardHeight
        gradient(RectF(26f, 0f, cardW - 26f, 80f), 28f, 0x77892f20, 0x64451a12)
        gradient(RectF(14f, 6f, cardW - 14f, 93f), 31f, 0x8b9f3523.toInt(), 0x74451a12)
        canvas.save()
        canvas.translate(0f, layout.deckOffsetY)
        val rect = RectF(0f, 0f, cardW, cardH)
        val edge = if (dark) 0xff21110e.toInt() else 0xff47291d.toInt()
        clipped(rect, 37f) {
            gradient(rect, 0f, if (dark) 0xff8c2216.toInt() else 0xffa74429.toInt(), edge)
            if (artwork != null && config.artworkTintEnabled) {
                val blurred = WidgetArtworkAndSurfaceRenderer.blurredArtwork(artwork)
                cover(rect, 0f, blurred, if (config.theme == WidgetTheme.LIQUID_GLASS) 148 else 105)
                blurred.recycle()
            }
            gradient(rect, 0f, 0x05ff9a55, 0x990d0704.toInt())
            if (config.theme == WidgetTheme.LIQUID_GLASS) {
                paint.shader = RadialGradient(
                    70f, cardH * 0.49f, maxOf(150f, cardW * 0.62f),
                    0x54ffb383, Color.TRANSPARENT, Shader.TileMode.CLAMP,
                )
                canvas.drawRect(rect, paint)
                paint.shader = null
            }
            icon(R.drawable.ic_sonata_moon, 23f, 22f, 11f, mutedWhite)
            label(strings.widget.widgetPreviewTitle, 34f, 22f, (cardW - 95f).coerceAtLeast(100f), 9f,
                mutedWhite, mediumFont, centeredVertically = true)
            val coverCardRect = layout.coverBounds.offset(0f, -layout.deckOffsetY)
            cover(coverCardRect.toRectF(), coverCardRect.width / 2f)
            val (playX, playY) = layout.centers.getValue(WidgetControl.PLAY)
            val playCardY = playY - layout.deckOffsetY
            fill(RectF(playX - 19f, playCardY - 19f, playX + 19f, playCardY + 19f), 19f, 0x41ffffff)
            glyph(layout, WidgetControl.PREVIOUS, white, 14f, layout.deckOffsetY)
            glyph(layout, WidgetControl.PLAY, white, 16f, layout.deckOffsetY)
            glyph(layout, WidgetControl.NEXT, white, 14f, layout.deckOffsetY)
            val infoTop = layout.infoBarTop
            gradient(RectF(9f, infoTop, cardW - 9f, infoTop + 49f), 20f, 0x45e19b74, 0x21ac714f)
            val infoTextW = (cardW - 99f).coerceAtLeast(80f)
            label(title, 21f, infoTop + 10f, infoTextW, 12.5f, white, titleFont, minSize = 10.5f)
            label(artist, 21f, infoTop + 29f, infoTextW, 9.5f, mutedWhite, mediumFont)
            glyph(layout, WidgetControl.SHARE, white, 14f, layout.deckOffsetY)
            glyph(layout, WidgetControl.LIKE, white, 15f, layout.deckOffsetY)
            val bottomTop = layout.bottomBarTop
            gradient(RectF(9f, bottomTop, cardW - 9f, bottomTop + 36f), 18f, 0x30e19b74, 0x19ac714f)
            glyph(layout, WidgetControl.SHUFFLE, if (snapshot.shuffleEnabled) amber else white, 14f, layout.deckOffsetY)
            glyph(layout, WidgetControl.REPEAT, if (snapshot.repeatMode != 0) amber else white, 14f, layout.deckOffsetY)
            val bottomMidY = bottomTop + 18f
            if (snapshot.repeatMode == 1) {
                label("1", cardW - 27f, bottomMidY, 5f, 6f, amber, titleFont, centeredVertically = true)
            }
            val elapsed = time(snapshot.positionMs)
            val remaining = if (snapshot.durationMs > 0) "−" + time(snapshot.durationMs - snapshot.positionMs) else "–:––"
            val elapsedWidth = measureLabel(elapsed, 8f, mediumFont)
            val remainingWidth = measureLabel(remaining, 8f, mediumFont)
            label(elapsed, 44f, bottomMidY, elapsedWidth + 2f, 8f, mutedWhite, mediumFont, centeredVertically = true)
            val remainingLeft = (cardW - 45f) - remainingWidth - 2f
            label(remaining, remainingLeft, bottomMidY, remainingWidth + 2f, 8f, mutedWhite, mediumFont,
                end = true, centeredVertically = true)
            progressBar(44f + elapsedWidth + 8f, remainingLeft - 8f, bottomMidY, 1.4f)
        }
        paint.color = 0x28ffffff
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 0.7f
        canvas.drawRoundRect(0.5f, 0.5f, cardW - 0.5f, cardH - 0.5f, 37f, 37f, paint)
        paint.style = Paint.Style.FILL
        canvas.restore()
    }

    private val locale: Locale get() = context.resources.configuration.locales[0]

    private fun playLabel() = if (snapshot.isPlaying) strings.widget.widgetCdPause else strings.widget.widgetCdPlay

    private fun totalTime() = if (snapshot.durationMs > 0) time(snapshot.durationMs) else "–:––"

    private fun time(ms: Long): String {
        val seconds = ms.coerceAtLeast(0) / 1_000
        return if (seconds >= 3600) String.format(locale, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
            else String.format(locale, "%d:%02d", seconds / 60, seconds % 60)
    }

    private fun waveform(start: Float, end: Float, y: Float, height: Float, ink: Int) {
        val head = start + (end - start) * progress
        for (i in 0..48) {
            val x = start + (end - start) * i / 48
            val played = x <= head && progress > 0f
            val bar = height * waveHeight(i) * if (played) 1f else .42f
            line(x, y - bar / 2, x, y + bar / 2, .85f, if (played) ink else ink and 0x00ffffff or 0x56000000)
        }
        if (progress > 0) {
            line(head, y - 16f, head, y + 15f, 1f, amber)
            paint.color = amber
            canvas.drawPath(Path().apply {
                moveTo(head - 2.5f, y - 21f)
                lineTo(head + 2.5f, y - 21f)
                lineTo(head, y - 16.5f)
                close()
            }, paint)
        }
    }

    private fun waveHeight(i: Int): Float =
        WAVE_HEIGHTS[i % WAVE_HEIGHTS.size] / 25f

    private fun progressBar(left: Float, right: Float, y: Float, stroke: Float) {
        line(left, y, right, y, stroke, 0x55ffffff)
        if (progress > 0f) line(left, y, left + (right - left) * progress, y, stroke, white)
    }

    private fun glyph(layout: WidgetLayout, control: WidgetControl, color: Int, size: Float, yOffset: Float = 0f) {
        val (x, centerY) = layout.centers.getValue(control)
        val y = centerY - yOffset
        when (control) {
            WidgetControl.PLAY -> playbackIcon(x, y, color, size)
            WidgetControl.PREVIOUS, WidgetControl.NEXT -> {
                val direction = if (control == WidgetControl.NEXT) 1f else -1f
                val outline = config.style == WidgetStyle.STACKED_AMBER
                val stroke = size * .075f
                val edge = x + direction * size * .37f
                val halfHeight = size * .31f
                line(edge, y - halfHeight, edge, y + halfHeight, stroke, color)
                paint.color = color
                paint.strokeJoin = Paint.Join.ROUND
                paint.style = if (outline) Paint.Style.STROKE else Paint.Style.FILL
                canvas.drawPath(Path().apply {
                    moveTo(x - direction * size * .33f, y - halfHeight)
                    lineTo(x + direction * size * .18f, y)
                    lineTo(x - direction * size * .33f, y + halfHeight)
                    close()
                }, paint)
                paint.style = Paint.Style.FILL
            }
            WidgetControl.LIKE -> icon(
                if (snapshot.isLiked) R.drawable.ic_widget_heart_filled else R.drawable.ic_widget_heart,
                x, y, size, color,
            )
            WidgetControl.SHARE -> icon(R.drawable.ic_widget_share, x, y, size, color)
            WidgetControl.SHUFFLE -> icon(R.drawable.ic_widget_shuffle, x, y, size, color)
            WidgetControl.REPEAT -> icon(R.drawable.ic_widget_repeat, x, y, size, color)
        }
    }

    private fun playbackIcon(x: Float, y: Float, color: Int, size: Float) {
        icon(if (snapshot.isPlaying) R.drawable.ic_player_pause else R.drawable.ic_player_play, x, y, size * 1.35f, color)
    }

    private fun icon(resource: Int, x: Float, y: Float, size: Float, color: Int) {
        val d = ContextCompat.getDrawable(context, resource)?.mutate() ?: return
        val r = size / 2f
        // Draw vectors at bitmap resolution so their internal bitmap cache stays sharp.
        canvas.save()
        canvas.translate(x - r, y - r)
        canvas.scale(1f / rasterScale, 1f / rasterScale)
        d.setBounds(0, 0, (size * rasterScale).roundToInt(), (size * rasterScale).roundToInt())
        d.setTint(color)
        d.draw(canvas)
        canvas.restore()
    }

    private fun label(
        text: String, x: Float, y: Float, width: Float, size: Float, color: Int,
        type: Typeface = bodyFont, end: Boolean = false, minSize: Float = size,
        centeredVertically: Boolean = false,
    ) {
        if (text.isBlank()) return
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = scaledTextSize(size)
            this.color = color
            typeface = type
            val measured = measureText(text)
            if (minSize < size && measured > width) {
                textSize = (textSize * width / measured).coerceAtLeast(scaledTextSize(minSize))
            }
        }
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width.toInt().coerceAtLeast(1))
            .setIncludePad(false)
            .setMaxLines(1)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setAlignment(if (end) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(if (end) TextDirectionHeuristics.LTR else TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .build()
        canvas.save()
        canvas.translate(x, if (centeredVertically) y - layout.height / 2f else y)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun scaledTextSize(size: Float): Float =
        size * context.resources.configuration.fontScale.coerceIn(1f, 1.2f)

    private fun measureLabel(text: String, size: Float, font: Typeface): Float = Paint().apply {
        textSize = scaledTextSize(size)
        typeface = font
    }.measureText(text)

    private fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Int) {
        paint.color = color
        paint.strokeWidth = width
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(x1, y1, x2, y2, paint)
    }

    private fun fill(rect: RectF, radius: Float, color: Int) {
        paint.color = color
        canvas.drawRoundRect(rect, radius, radius, paint)
    }

    private fun gradient(rect: RectF, radius: Float, top: Int, bottom: Int) {
        paint.color = white
        paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, top, bottom, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.shader = null
    }

    private fun cover(rect: RectF, radius: Float, source: Bitmap? = artwork, alpha: Int = 255) {
        if (source == null) {
            gradient(rect, radius, 0xff414446.toInt(), 0xff222628.toInt())
            icon(R.drawable.ic_sonata_moon, rect.centerX(), rect.centerY(), rect.width() * .34f, mutedWhite)
            return
        }
        val scale = max(rect.width() / source.width, rect.height() / source.height)
        paint.color = white
        paint.alpha = alpha
        paint.shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply {
                setScale(scale, scale)
                postTranslate(rect.centerX() - source.width * scale / 2, rect.centerY() - source.height * scale / 2)
            })
        }
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.shader = null
        paint.alpha = 255
    }

    private inline fun clipped(rect: RectF, radius: Float, block: () -> Unit) {
        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) })
        block()
        canvas.restore()
    }

    private companion object {
        const val RENDER_SCALE = 3
        // Fixed display pattern. The highlighted segment follows the actual playback position.
        val WAVE_HEIGHTS = intArrayOf(18, 5, 8, 13, 20, 11, 24, 16, 25, 11, 4, 8, 5, 12, 3, 17, 10, 20, 24, 13, 19, 9, 25)
    }
}
