package dev.sonata.android.playback

import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import androidx.core.content.ContextCompat
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import dev.sonata.android.data.CarLyricsLines
import dev.sonata.android.data.CarLyricsStyle
import dev.sonata.android.data.LyricsTranslator
import dev.sonata.android.ui.LYRIC_SYNC_LEAD_MS
import dev.sonata.android.ui.buildKaraokeSpans
import dev.sonata.android.ui.lyrics.isParentheticalBackgroundLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidTrack
import java.io.ByteArrayOutputStream
import java.text.BreakIterator
import java.util.Locale

internal data class CarLyricOverlay(
    val mediaId: String,
    val title: String,
    val artist: String,
    val artworkJpeg: ByteArray?,
    val subtitle: String? = null,
)

internal data class CarLyricsButtonState(
    val showing: Boolean,
    val carEnabled: Boolean,
    val phoneEnabled: Boolean,
)

internal data class CarLyricText(
    val title: String,
    val artist: String,
    val subtitle: String?,
)

internal fun carLyricsActive(
    inCar: Boolean,
    onPhone: Boolean,
    carConnected: Boolean,
    driving: Boolean,
): Boolean = (inCar && carConnected && driving) || onPhone

internal fun carLyricsButtonState(
    inCar: Boolean,
    onPhone: Boolean,
    driving: Boolean,
): CarLyricsButtonState {
    val showing = carLyricsActive(inCar, onPhone, carConnected = driving, driving = driving)
    return if (driving) {
        CarLyricsButtonState(showing = showing, carEnabled = !showing, phoneEnabled = if (showing) false else onPhone)
    } else {
        CarLyricsButtonState(showing = showing, carEnabled = inCar, phoneEnabled = !showing)
    }
}

private val voiceTag = Regex("""^(?:v[12]|bg)\s*:\s*""", RegexOption.IGNORE_CASE)
private val lyricMarkup = Regex("""</?(?:i|b|u)>|<\d{1,3}:\d{2}(?:[.:]\d+)?>|\[\d{1,3}:\d{2}(?:[.:]\d+)?]""", RegexOption.IGNORE_CASE)
private val lyricNoise = Regex("""[\p{Cc}\p{Z}\u200B\uFEFF\uFFFD♪♫♬♩]+""")
private val backingPhrase = Regex("""\([^()]*\)|（[^（）]*）""")

internal fun cleanCarLyric(raw: String): String {
    val text = raw.replace(lyricMarkup, "").replace(lyricNoise, " ").trim()
        .replace(voiceTag, "")
        .replace("&amp;", "&").replace("&apos;", "'").replace("&#39;", "'").replace("&quot;", "\"")
    val lead = text.replace(backingPhrase, " ").replace(lyricNoise, " ").trim()
    return lead.takeIf { it.any(Char::isLetterOrDigit) }
        ?: text.trim('(', ')', '（', '）', ' ').takeIf { it.any(Char::isLetterOrDigit) }.orEmpty()
}

// Keep the phone's original lines and word timings intact. Do not let backing vocals
// replace a lead line. A track consisting entirely of parenthesized lines is still usable.
internal fun carLyricLines(source: List<AndroidLyricLine>): List<AndroidLyricLine> {
    val visible = source.mapNotNull { line ->
        if (!line.timeSecs.isFinite() || line.timeSecs < 0.0) return@mapNotNull null
        val text = cleanCarLyric(line.text)
        if (text.isEmpty()) return@mapNotNull null
        val raw = line.text.trim()
        val body = raw.replace(voiceTag, "").replace('（', '(').replace('）', ')')
        val backing = raw.startsWith("bg:", ignoreCase = true) || isParentheticalBackgroundLine(body)
        backing to line.copy(text = text)
    }
    val lead = visible.filterNot { it.first }
    return lead.ifEmpty { visible }.map { it.second }.sortedBy { it.timeSecs }
}

internal fun carLyricPages(
    line: String,
    songTitle: String,
    songArtist: String,
    keepTitle: Boolean,
    linesMode: CarLyricsLines,
    translation: String? = null,
): List<CarLyricText> {
    if (keepTitle) return listOf(CarLyricText(songTitle, songArtist, songArtist))
    val translated = translation?.let(::cleanCarLyric)?.takeIf { it.isNotBlank() && !it.equals(line, ignoreCase = true) }
    val rows = CarLyricsCard.wrapLyric(line)
    if (translated != null) {
        val translatedRows = CarLyricsCard.wrapLyric(translated)
        return List(maxOf(rows.size, translatedRows.size)) { i ->
            val second = translatedRows.getOrElse(i) { "" }
            CarLyricText(rows.getOrElse(i) { rows.last() }, second, second)
        }
    }
    val rowsPerPage = if (linesMode == CarLyricsLines.WRAP_TWO) 2 else 1
    return rows.chunked(rowsPerPage).map { page ->
        val second = page.getOrNull(1).orEmpty()
        CarLyricText(page.first(), second, second)
    }
}

internal fun carLyricPageIndex(
    line: AndroidLyricLine,
    nextStartSecs: Double?,
    adjustedMs: Long,
    pages: List<CarLyricText>,
): Int {
    if (pages.size <= 1) return 0
    val start = (line.timeSecs * 1000).toLong()
    val end = line.words.lastOrNull()?.endSecs?.takeIf { it.isFinite() && it > line.timeSecs }
        ?.let { minOf(it, nextStartSecs ?: it) } ?: nextStartSecs
    // Untimed final lines have no next cue. Allow two seconds per page.
    val duration = end?.let { (it * 1000).toLong() - start }?.takeIf { it > 0 } ?: (pages.size * 2000L)
    return (((adjustedMs - start).coerceIn(0L, duration) * pages.size) / duration)
        .toInt().coerceAtMost(pages.lastIndex)
}

/**
 * Tracks whether the phone is actively projecting to Android Auto, in car mode, or running on
 * Android Automotive OS. Android Auto keeps a background resume connection alive even when not
 * driving, so [driving] separates real projection from idle resume connections.
 */
class CarState(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onChange: (Boolean) -> Unit,
) {
    @Volatile
    var driving: Boolean = false
        private set

    private val isAutomotive = context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)
    private var registered = false
    private val updateMutex = Mutex()
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) = update()
    }

    fun start() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(UiModeManager.ACTION_ENTER_CAR_MODE)
            addAction(UiModeManager.ACTION_EXIT_CAR_MODE)
            addAction(ACTION_CAR_CONNECTION_UPDATED)
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            registered = true
        }
        update()
    }

    fun stop() {
        if (registered) {
            runCatching { context.unregisterReceiver(receiver) }
        }
        registered = false
    }

    fun update() {
        scope.launch {
            updateMutex.withLock {
                val now = isAutomotive || withContext(Dispatchers.IO) { isCarMode() || isProjecting() }
                if (now != driving) {
                    driving = now
                    onChange(now)
                }
            }
        }
    }

    private fun isCarMode(): Boolean =
        context.getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_CAR

    private fun isProjecting(): Boolean = runCatching {
        context.contentResolver.query(
            Uri.parse("content://androidx.car.app.connection"),
            arrayOf("CarConnectionState"),
            null,
            null,
            null,
        )?.use { cursor ->
            cursor.moveToNext() && cursor.getInt(cursor.getColumnIndexOrThrow("CarConnectionState")) != 0
        } ?: false
    }.getOrDefault(false)

    companion object {
        const val ACTION_CAR_CONNECTION_UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"
    }
}

/**
 * Renders 720x720 blurred-cover lyric cards (with optional word-timed karaoke highlight and
 * translation line) and performs grapheme-aware lyric line splitting for Android Auto titles.
 */
object CarLyricsCard {
    const val SIZE = 720
    const val TITLE_CELLS = 32
    private const val ZWJ = 0x200D
    private const val CLOSERS = "、。，．・：；？！）］｝」』】〕〉》〗〙ー々ゝゞヽヾ…‥’”,.!?:;)]}"
    private const val OPENERS = "（［｛「『【〔〈《〖〘‘“([{"

    private val bold: Typeface by lazy { Typeface.create("sans-serif", Typeface.BOLD) }
    private val medium: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }

    fun lineAt(lines: List<AndroidLyricLine>, positionMs: Long, offsetMs: Long = 0L): Int {
        val adjustedMs = positionMs - offsetMs + LYRIC_SYNC_LEAD_MS
        var idx = -1
        for (i in lines.indices) {
            val timeSecs = lines[i].timeSecs
            if (!timeSecs.isFinite() || timeSecs < 0.0) continue
            val timeMs = (timeSecs * 1_000.0).toLong()
            if (timeMs <= adjustedMs) idx = i else break
        }
        return idx
    }

    fun sungWordCount(line: AndroidLyricLine, positionMs: Long, offsetMs: Long = 0L): Int {
        if (line.words.isEmpty()) return -1
        val adjustedMs = positionMs - offsetMs + LYRIC_SYNC_LEAD_MS
        return line.words.count { word ->
            word.startSecs.isFinite() && (word.startSecs * 1_000.0).toLong() <= adjustedMs
        }
    }

    internal fun sungTextEnd(line: AndroidLyricLine, sungWords: Int): Int {
        if (sungWords <= 0) return 0
        if (sungWords >= line.words.size) return line.text.length
        val start = (line.timeSecs * 1_000).toLong()
        val end = ((line.words.last().endSecs ?: line.timeSecs) * 1_000).toLong()
        return buildKaraokeSpans(line.text, start, end, line.words)
            .getOrNull(sungWords - 1)?.endChar ?: 0
    }

    suspend fun loadCoverAndBlur(context: Context, thumbnailUrl: String?): Pair<Bitmap, Bitmap>? {
        val url = thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val request = ImageRequest.Builder(context)
            .data(url)
            .size(256)
            .allowHardware(false)
            .build()
        val raw = (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image?.toBitmap()
            ?: return null
        if (raw.width <= 0 || raw.height <= 0 || raw.isRecycled) return null
        var crisp: Bitmap? = null
        var tiny: Bitmap? = null
        var mid: Bitmap? = null
        var blurred: Bitmap? = null
        return try {
            val side = minOf(raw.width, raw.height)
            val cropX = (raw.width - side) / 2
            val cropY = (raw.height - side) / 2
            val cropped = Bitmap.createBitmap(raw, cropX, cropY, side, side)
            crisp = if (cropped.width == 256 && cropped.height == 256 && cropped !== raw) {
                cropped
            } else {
                val scaled = Bitmap.createScaledBitmap(cropped, 256, 256, true)
                if (cropped !== raw && cropped !== scaled) cropped.recycle()
                if (scaled === raw) scaled.copy(Bitmap.Config.ARGB_8888, false) else scaled
            }
            // Fast smooth blur via downscale + upscale with bilinear filtering.
            tiny = Bitmap.createScaledBitmap(crisp, 12, 12, true)
            mid = Bitmap.createScaledBitmap(tiny, 90, 90, true)
            blurred = Bitmap.createScaledBitmap(mid, SIZE, SIZE, true)
            if (tiny !== crisp && tiny !== blurred) tiny.recycle()
            if (mid !== tiny && mid !== crisp && mid !== blurred) mid.recycle()
            if (blurred === crisp) {
                blurred = crisp.copy(Bitmap.Config.ARGB_8888, false)
            }
            crisp to blurred
        } catch (error: Throwable) {
            tiny?.takeIf { it !== raw && it !== crisp && it !== blurred && !it.isRecycled }?.recycle()
            mid?.takeIf { it !== raw && it !== crisp && it !== blurred && !it.isRecycled }?.recycle()
            blurred?.takeIf { it !== raw && it !== crisp && !it.isRecycled }?.recycle()
            crisp?.takeIf { it !== raw && !it.isRecycled }?.recycle()
            null
        }
    }

    suspend fun loadBlurredBackground(context: Context, thumbnailUrl: String?): Bitmap? {
        val pair = loadCoverAndBlur(context, thumbnailUrl) ?: return null
        if (!pair.first.isRecycled) pair.first.recycle()
        return pair.second
    }

    fun render(
        background: Bitmap?,
        lines: List<AndroidLyricLine>,
        index: Int,
        sungWords: Int,
        translation: String? = null,
        coverArt: Bitmap? = null,
    ): Bitmap {
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        if (background != null && !background.isRecycled) {
            canvas.drawBitmap(background, 0f, 0f, null)
        } else {
            canvas.drawPaint(
                Paint().apply {
                    shader = LinearGradient(
                        0f, 0f, SIZE.toFloat(), SIZE.toFloat(),
                        0xFF2A1B5C.toInt(), 0xFF0E0E14.toInt(),
                        Shader.TileMode.CLAMP,
                    )
                },
            )
        }
        val currentLine = lines[index]
        val prevText = lines.take(index).lastOrNull { it.text.isNotBlank() }?.text
        val nextText = lines.drop(index + 1).firstOrNull { it.text.isNotBlank() }?.text
        val translated = translation?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals(currentLine.text.trim(), ignoreCase = true)
        }
        val mainText: CharSequence = if (sungWords >= 0 && currentLine.words.isNotEmpty()) {
            val sungLen = sungTextEnd(currentLine, sungWords)
            SpannableString(currentLine.text).apply {
                if (sungLen < length) {
                    setSpan(
                        ForegroundColorSpan(Color.argb(105, 255, 255, 255)),
                        sungLen,
                        length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
        } else {
            currentLine.text
        }

        if (coverArt != null && !coverArt.isRecycled) {
            renderSplitLayout(canvas, currentLine, mainText, prevText, nextText, translated, coverArt)
            return out
        }

        canvas.drawColor(Color.argb(125, 0, 0, 0))
        canvas.drawPaint(
            Paint().apply {
                shader = LinearGradient(
                    0f, 0f, 0f, SIZE.toFloat(),
                    Color.argb(40, 0, 0, 0),
                    Color.argb(155, 0, 0, 0),
                    Shader.TileMode.CLAMP,
                )
            },
        )

        val margin = 56
        val width = SIZE - margin * 2

        val mainPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = bold
            color = Color.WHITE
        }
        val maxMainHeight = if (translated != null) SIZE * 0.40f else SIZE * 0.50f
        var mainTextSize = 74f
        var currentLayout: StaticLayout
        while (true) {
            mainPaint.textSize = mainTextSize
            currentLayout = buildLayout(mainText, mainPaint, width, 4)
            if ((currentLayout.lineCount <= 3 && currentLayout.height <= maxMainHeight) || mainTextSize <= 40f) {
                break
            }
            mainTextSize -= 4f
        }

        val prevPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = medium
            this.textSize = 34f
            color = Color.argb(95, 255, 255, 255)
        }
        val prevLayout = prevText?.let { buildLayout(it, prevPaint, width, 1) }
        val transPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = medium
            this.textSize = 36f
            color = Color.argb(215, 255, 255, 255)
        }
        val transLayout = translated?.let { buildLayout(it, transPaint, width, 2) }
        val nextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = bold
            this.textSize = 38f
            color = Color.argb(150, 255, 255, 255)
        }
        val nextLayout = nextText?.let { buildLayout(it, nextPaint, width, 1) }

        val gap = 30
        val transGap = 14
        val total = (prevLayout?.height?.plus(gap) ?: 0) +
            currentLayout.height +
            (transLayout?.height?.plus(transGap) ?: 0) +
            (nextLayout?.height?.plus(gap) ?: 0)
        var y = ((SIZE - total) / 2f).coerceAtLeast(40f)

        fun draw(layout: StaticLayout, after: Int = gap) {
            canvas.save()
            canvas.translate(margin.toFloat(), y)
            layout.draw(canvas)
            canvas.restore()
            y += layout.height + after
        }

        prevLayout?.let { draw(it) }
        draw(currentLayout, if (transLayout != null) transGap else gap)
        transLayout?.let { draw(it) }
        nextLayout?.let { draw(it) }
        return out
    }

    private fun renderSplitLayout(
        canvas: Canvas,
        currentLine: AndroidLyricLine,
        mainText: CharSequence,
        prevText: String?,
        nextText: String?,
        translated: String?,
        coverArt: Bitmap,
    ) {
        val sizeF = SIZE.toFloat()
        canvas.drawColor(Color.argb(95, 0, 0, 0))
        // Smooth dark left scrim for high lyric contrast on bright album covers.
        canvas.drawPaint(
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, 0f, sizeF * 0.80f, 0f,
                    intArrayOf(
                        Color.argb(214, 0, 0, 0),
                        Color.argb(188, 0, 0, 0),
                        Color.argb(92, 0, 0, 0),
                        Color.argb(38, 0, 0, 0),
                    ),
                    floatArrayOf(0f, 0.56f, 0.84f, 1f),
                    Shader.TileMode.CLAMP,
                )
            },
        )
        canvas.drawPaint(
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, 0f, 0f, sizeF,
                    Color.argb(24, 0, 0, 0),
                    Color.argb(100, 0, 0, 0),
                    Shader.TileMode.CLAMP,
                )
            },
        )

        // Left column (~58%): left-aligned synced/karaoke lyrics.
        val leftX = 42f
        val leftWidth = 402
        val maxMainHeight = if (translated != null) SIZE * 0.42f else SIZE * 0.52f
        val mainPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = bold
            color = Color.WHITE
        }
        var mainTextSize = if (currentLine.text.length > 52) 48f else 56f
        var currentLayout: StaticLayout
        while (true) {
            mainPaint.textSize = mainTextSize
            currentLayout = buildLayout(mainText, mainPaint, leftWidth, 4)
            if ((currentLayout.lineCount <= 4 && currentLayout.height <= maxMainHeight) || mainTextSize <= 30f) {
                break
            }
            mainTextSize -= 4f
        }

        val prevPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = medium
            textSize = 26f
            color = Color.argb(115, 255, 255, 255)
        }
        val prevLayout = prevText?.let { buildLayout(it, prevPaint, leftWidth, 2) }
        val transPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = medium
            textSize = 27f
            color = Color.argb(215, 255, 255, 255)
        }
        val transLayout = translated?.let { buildLayout(it, transPaint, leftWidth, 2) }
        val nextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = bold
            textSize = 28f
            color = Color.argb(160, 255, 255, 255)
        }
        val nextLayout = nextText?.let { buildLayout(it, nextPaint, leftWidth, 2) }

        val gap = 24
        val transGap = 12
        val total = (prevLayout?.height?.plus(gap) ?: 0) +
            currentLayout.height +
            (transLayout?.height?.plus(transGap) ?: 0) +
            (nextLayout?.height?.plus(gap) ?: 0)
        var y = ((SIZE - total) / 2f).coerceAtLeast(36f)

        fun drawLeft(layout: StaticLayout, after: Int = gap) {
            canvas.save()
            canvas.translate(leftX, y)
            layout.draw(canvas)
            canvas.restore()
            y += layout.height + after
        }

        prevLayout?.let { drawLeft(it) }
        drawLeft(currentLayout, if (transLayout != null) transGap else gap)
        transLayout?.let { drawLeft(it) }
        nextLayout?.let { drawLeft(it) }

        // Right column (~34%): crisp rounded 210x210 mini album cover.
        val coverSize = 210f
        val coverLeft = 468f
        val coverTop = (SIZE - coverSize) / 2f
        val coverRect = RectF(coverLeft, coverTop, coverLeft + coverSize, coverTop + coverSize)
        val cornerRadius = 24f

        // Soft layered drop shadow for crisp separation without hardware-layer quirks.
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(38, 0, 0, 0)
        }
        canvas.drawRoundRect(
            RectF(coverRect.left - 6f, coverRect.top + 6f, coverRect.right + 6f, coverRect.bottom + 18f),
            cornerRadius + 6f,
            cornerRadius + 6f,
            shadowPaint,
        )
        shadowPaint.color = Color.argb(56, 0, 0, 0)
        canvas.drawRoundRect(
            RectF(coverRect.left - 2f, coverRect.top + 4f, coverRect.right + 2f, coverRect.bottom + 12f),
            cornerRadius + 2f,
            cornerRadius + 2f,
            shadowPaint,
        )

        // Center-crop cover art using BitmapShader for smooth anti-aliased rounded corners.
        val srcW = coverArt.width.toFloat()
        val srcH = coverArt.height.toFloat()
        val scale = maxOf(coverSize / srcW, coverSize / srcH)
        val dx = coverLeft + (coverSize - srcW * scale) / 2f
        val dy = coverTop + (coverSize - srcH * scale) / 2f
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        val coverShader = BitmapShader(coverArt, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(matrix)
        }
        val coverPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = coverShader
        }
        canvas.drawRoundRect(coverRect, cornerRadius, cornerRadius, coverPaint)

        // Thin white rim stroke.
        val inset = 0.75f
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.argb(56, 255, 255, 255)
        }
        canvas.drawRoundRect(
            RectF(coverRect.left + inset, coverRect.top + inset, coverRect.right - inset, coverRect.bottom - inset),
            cornerRadius - inset,
            cornerRadius - inset,
            rimPaint,
        )
    }

    fun encodeJpeg(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use { out ->
        bitmap.compress(Bitmap.CompressFormat.JPEG, 86, out)
        out.toByteArray()
    }

    private fun buildLayout(text: CharSequence, paint: TextPaint, width: Int, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.04f)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

    /**
     * Splits a long lyric line across media title and subtitle while respecting grapheme
     * clusters (emoji ZWJ sequences, flags, combining accents), CJK line breaks, and RTL order.
     */
    internal fun wrapLyric(text: String, maxTitle: Int = TITLE_CELLS): List<String> {
        val max = maxTitle.coerceAtLeast(1)
        val trimmed = text.trim()
        val bounds = graphemeBounds(trimmed)
        val rows = mutableListOf<String>()
        var start = 0
        while (start < bounds.lastIndex) {
            var end = start
            var width = 0
            var wordBreak = -1
            while (end < bounds.lastIndex) {
                val at = bounds[end]
                if (end > start && wordEnds(trimmed, bounds[end - 1], at)) wordBreak = end
                width += cellWidth(trimmed.codePointAt(at))
                if (width > max && end > start) break
                end++
            }
            if (end < bounds.lastIndex && wordBreak > start) end = wordBreak
            rows += trimmed.substring(bounds[start], bounds[end]).trim()
            start = end
            while (start < bounds.lastIndex && trimmed[bounds[start]].isWhitespace()) start++
        }
        return rows
    }

    private fun graphemeBounds(text: String): IntArray {
        val out = ArrayList<Int>()
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        var i = iterator.first()
        while (i != BreakIterator.DONE) {
            if (i == 0 || i == text.length || !isJoined(text, i)) out += i
            i = iterator.next()
        }
        if (out.isEmpty() || out.last() != text.length) out += text.length
        return out.toIntArray()
    }

    private fun isJoined(text: String, index: Int): Boolean {
        if (Character.isLowSurrogate(text[index]) && Character.isHighSurrogate(text[index - 1])) return true
        val before = text.codePointBefore(index)
        val after = text.codePointAt(index)
        if (before == ZWJ || after == ZWJ) return true
        if (after in 0xFE00..0xFE0F || after in 0x1F3FB..0x1F3FF || after in 0xE0020..0xE007F || after == 0x20E3) {
            return true
        }
        when (Character.getType(after)) {
            Character.NON_SPACING_MARK.toInt(),
            Character.ENCLOSING_MARK.toInt(),
            Character.COMBINING_SPACING_MARK.toInt(),
            -> return true
        }
        if (isRegionalIndicator(before) && isRegionalIndicator(after)) {
            var count = 0
            var j = index
            while (j > 0 && isRegionalIndicator(text.codePointBefore(j))) {
                count++
                j -= 2
            }
            return count % 2 == 1
        }
        return false
    }

    private fun isRegionalIndicator(cp: Int): Boolean = cp in 0x1F1E6..0x1F1FF

    private fun wordEnds(text: String, prev: Int, at: Int): Boolean {
        val nextCp = text.codePointAt(at)
        if (Character.isWhitespace(nextCp)) return true
        val prevCp = text.codePointAt(prev)
        if (Character.isWhitespace(prevCp)) return false
        if (!cutsAnywhere(prevCp) && !cutsAnywhere(nextCp)) return false
        return !(nextCp < 0x10000 && nextCp.toChar() in CLOSERS) &&
            !(prevCp < 0x10000 && prevCp.toChar() in OPENERS)
    }

    private fun cutsAnywhere(cp: Int): Boolean =
        isWide(cp) && !(cp in 0x1100..0x115F || cp in 0x3130..0x318F || cp in 0xAC00..0xD7A3)

    // Android Auto supplies no text bounds. Reserve two cells for wide glyphs.
    private fun cellWidth(cp: Int): Int =
        if (isWide(cp) || cp in 0x1F1E6..0x1F1FF || cp.toChar() in "MW@%") 2 else 1

    private fun isWide(cp: Int): Boolean =
        cp in 0x1100..0x115F || cp in 0x2E80..0xA4CF || cp in 0xAC00..0xD7A3 ||
            cp in 0xF900..0xFAFF || cp in 0xFE30..0xFE4F || cp in 0xFF00..0xFF60 ||
            cp in 0xFFE0..0xFFE6 || cp in 0x1F000..0x1FAFF || cp in 0x20000..0x3FFFD
}

data class CarLyricsConfig(
    val inCarEnabled: Boolean = true,
    val onPhoneEnabled: Boolean = false,
    val style: CarLyricsStyle = CarLyricsStyle.KARAOKE,
    val keepTitle: Boolean = false,
    val linesMode: CarLyricsLines = CarLyricsLines.WRAP_TWO,
    val translationEnabled: Boolean = false,
    val translationLang: String = "en",
    val offsetMs: Long = 0L,
)

/**
 * Drives periodic synced/word-synced lyric overlays onto [MediaLibrarySession] without mutating
 * the underlying ExoPlayer or Sonata's in-app Now Playing state.
 */
internal class CarLyricsDriver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val configProvider: () -> CarLyricsConfig,
    private val activeTrackProvider: () -> AndroidTrack?,
    private val lyricsProvider: (AndroidTrack) -> List<AndroidLyricLine>,
    private val positionMsProvider: () -> Long,
    private val isPlayingProvider: () -> Boolean,
    private val onOverlayChanged: (CarLyricOverlay?) -> Unit,
    private val onPlaceChanged: () -> Unit,
    private val onToggleSettings: (carEnabled: Boolean, phoneEnabled: Boolean) -> Unit,
) {
    @Volatile
    var carConnected: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (value) carState.update()
                refresh()
            }
        }

    private val carState = CarState(context, scope) { refresh() }
    private var lastPlace: Boolean? = null
    private var trackId: String? = null
    private var track: AndroidTrack? = null
    private var sourceLines: List<AndroidLyricLine> = emptyList()
    private var lines: List<AndroidLyricLine> = emptyList()
    private var pages: List<CarLyricText> = emptyList()
    private var translationKey: String? = null
    private var translatedLines: List<String>? = null
    private val artworkLock = Any()
    private var background: Bitmap? = null
    private var coverArt: Bitmap? = null
    private var loadJob: Job? = null
    private var translateJob: Job? = null
    private var tickJob: Job? = null
    private var lastArtAt: Long = 0L
    private var lastKey: ShownKey? = null

    private data class ShownKey(
        val index: Int,
        val sungWords: Int,
        val page: Int,
        val style: CarLyricsStyle,
        val keepTitle: Boolean,
        val linesMode: CarLyricsLines,
        val translated: String?,
    )

    val isActive: Boolean
        get() {
            val cfg = configProvider()
            return carLyricsActive(cfg.inCarEnabled, cfg.onPhoneEnabled, carConnected, carState.driving)
        }

    val buttonState: CarLyricsButtonState
        get() {
            val cfg = configProvider()
            return carLyricsButtonState(cfg.inCarEnabled, cfg.onPhoneEnabled, carConnected && carState.driving)
        }

    fun start() = carState.start()

    fun stop() {
        carState.stop()
        loadJob?.cancel()
        translateJob?.cancel()
        tickJob?.cancel()
        loadJob = null
        translateJob = null
        tickJob = null
        replaceArtwork(null, null)
    }

    fun toggle() {
        val next = buttonState
        onToggleSettings(next.carEnabled, next.phoneEnabled)
        refresh()
    }

    fun refresh() {
        val inCar = carConnected && carState.driving
        if (lastPlace != inCar) {
            val first = lastPlace == null
            lastPlace = inCar
            if (!first) onPlaceChanged()
        }
        if (!isActive) {
            tickJob?.cancel()
            tickJob = null
            translateJob?.cancel()
            translateJob = null
            clear()
            return
        }
        val current = activeTrackProvider()
        if (current == null) {
            clear()
            return
        }
        if (current.id != trackId) loadTrack(current)
        if (configProvider().style != CarLyricsStyle.TEXT && !hasArtwork() && loadJob == null) {
            loadBackground(current)
        }
        val currentLines = lyricsProvider(current)
        if (sourceLines !== currentLines) {
            sourceLines = currentLines
            lines = carLyricLines(currentLines).takeIf { source ->
                source.any { it.timeSecs.isFinite() && it.timeSecs > 0.0 && it.text.isNotBlank() }
            }.orEmpty()
            translationKey = null
            translatedLines = null
            lastKey = null
            if (lines.isEmpty()) clear()
        }
        translateIfNeeded()
        if (tickJob?.isActive != true) {
            tickJob = scope.launch {
                while (isActive) {
                    try {
                        tick()
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        android.util.Log.w("CarLyrics", "Failed to update the lyric card", error)
                        clear()
                        delay(1_000L)
                    }
                    delay(if (isPlayingProvider()) 90L else 600L)
                }
            }
        }
    }

    private fun loadTrack(next: AndroidTrack) {
        trackId = next.id
        track = next
        sourceLines = emptyList()
        lines = emptyList()
        translationKey = null
        translatedLines = null
        replaceArtwork(null, null)
        lastKey = null
        onOverlayChanged(null)
        loadJob?.cancel()
        translateJob?.cancel()
        loadJob = null
    }

    private fun hasArtwork(): Boolean = synchronized(artworkLock) {
        background != null && coverArt != null
    }

    private fun replaceArtwork(nextCover: Bitmap?, nextBg: Bitmap?) {
        synchronized(artworkLock) {
            val oldBg = background
            val oldCover = coverArt
            background = nextBg
            coverArt = nextCover
            if (oldBg != null && oldBg !== nextBg && oldBg !== nextCover && !oldBg.isRecycled) {
                oldBg.recycle()
            }
            if (oldCover != null && oldCover !== nextCover && oldCover !== nextBg && !oldCover.isRecycled) {
                oldCover.recycle()
            }
        }
    }

    private fun loadBackground(next: AndroidTrack) {
        loadJob = scope.launch {
            val pair = withContext(Dispatchers.IO) {
                runCatching { CarLyricsCard.loadCoverAndBlur(context, next.thumbnailUrl) }.getOrNull()
            }
            if (trackId != next.id) {
                pair?.first?.takeIf { !it.isRecycled }?.recycle()
                pair?.second?.takeIf { !it.isRecycled }?.recycle()
                return@launch
            }
            replaceArtwork(pair?.first, pair?.second)
            lastKey = null
        }
    }

    private fun translateIfNeeded() {
        val cfg = configProvider()
        val id = trackId
        val activeLines = lines
        if (!cfg.translationEnabled || id == null || activeLines.isEmpty()) {
            translateJob?.cancel()
            translateJob = null
            if (translatedLines != null || translationKey != null) {
                translatedLines = null
                translationKey = null
                lastKey = null
            }
            return
        }
        val key = "$id|${cfg.translationLang}|${activeLines.size}"
        if (key == translationKey) return
        translationKey = key
        translatedLines = null
        lastKey = null
        translateJob?.cancel()
        translateJob = scope.launch {
            val rawTexts = activeLines.map { it.text }
            val result = runCatching {
                LyricsTranslator.translateLines("car|$id|${rawTexts.hashCode()}", rawTexts, cfg.translationLang)
            }.getOrNull()
            if (translationKey == key) {
                translatedLines = result
                lastKey = null
            }
        }
    }

    private suspend fun tick() {
        val currentTrack = track ?: return
        val activeLines = lines
        if (activeLines.isEmpty() || activeTrackProvider()?.id != currentTrack.id) {
            clear()
            return
        }
        val cfg = configProvider()
        val pos = positionMsProvider()
        val idx = CarLyricsCard.lineAt(activeLines, pos, cfg.offsetMs)
        val line = activeLines.getOrNull(idx)
        if (line == null || line.text.isBlank()) {
            clear()
            return
        }
        val sung = if (cfg.style == CarLyricsStyle.KARAOKE && line.words.isNotEmpty()) {
            CarLyricsCard.sungWordCount(line, pos, cfg.offsetMs)
        } else {
            -1
        }
        val keepTitle = cfg.keepTitle && cfg.style != CarLyricsStyle.TEXT
        val translated = if (cfg.translationEnabled) {
            translatedLines?.getOrNull(idx)?.trim()?.takeIf {
                it.isNotEmpty() && !it.equals(line.text.trim(), ignoreCase = true)
            }
        } else {
            null
        }
        val previous = lastKey
        val sameLine = previous != null && previous.index == idx &&
            previous.style == cfg.style && previous.keepTitle == keepTitle &&
            previous.linesMode == cfg.linesMode && previous.translated == translated
        if (!sameLine) {
            pages = carLyricPages(line.text, currentTrack.title, currentTrack.artist, keepTitle, cfg.linesMode, translated)
        }
        val page = carLyricPageIndex(
            line, activeLines.getOrNull(idx + 1)?.timeSecs, pos - cfg.offsetMs + LYRIC_SYNC_LEAD_MS, pages,
        )
        val key = ShownKey(idx, sung, page, cfg.style, keepTitle, cfg.linesMode, translated)
        if (key == previous) return

        val now = android.os.SystemClock.elapsedRealtime()
        if (sameLine && previous?.page == page && now - lastArtAt < 280L) return
        val text = pages[page]
        val artJpeg = if (cfg.style == CarLyricsStyle.TEXT) {
            null
        } else {
            withContext(Dispatchers.Default) {
                val bmp = synchronized(artworkLock) {
                    CarLyricsCard.render(background, activeLines, idx, sung, translated, coverArt = coverArt)
                }
                try {
                    CarLyricsCard.encodeJpeg(bmp)
                } finally {
                    bmp.recycle()
                }
            }
        }
        if (trackId != currentTrack.id || lines !== activeLines || !isActive || configProvider() != cfg) return
        lastArtAt = now
        lastKey = key
        onOverlayChanged(CarLyricOverlay(currentTrack.id, text.title, text.artist, artJpeg, text.subtitle))
    }

    private fun clear() {
        lastKey = null
        onOverlayChanged(null)
    }
}
