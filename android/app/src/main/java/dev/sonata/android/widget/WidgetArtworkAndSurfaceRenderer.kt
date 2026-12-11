package dev.sonata.android.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import dev.sonata.android.data.SonataThumbnailInterceptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

/** Loads bounded software artwork and prepares its blurred widget backdrop. */
internal object WidgetArtworkAndSurfaceRenderer {

    private const val MAX_ARTWORK_LOAD_PX = 512

    suspend fun loadArtworkBitmap(
        context: Context,
        artworkUrl: String?,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val raw = artworkUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext null
        val normalized = SonataThumbnailInterceptor.normalizeCoverUrl(raw) ?: raw

        val cacheKey = "$MAX_ARTWORK_LOAD_PX:$normalized"
        SonataWidgetStateStore.readCachedArtwork(context, cacheKey)?.let { cached ->
            return@withContext ensureSoftwareArgb8888(cached)
        }

        val decoded = when {
            normalized.startsWith("content://", ignoreCase = true) -> {
                decodeFromContentUri(context, Uri.parse(normalized))
            }
            normalized.startsWith("file://", ignoreCase = true) -> {
                val path = Uri.parse(normalized).path
                if (!path.isNullOrBlank()) decodeFromFile(File(path)) else null
            }
            normalized.startsWith("/") -> {
                decodeFromFile(File(normalized))
            }
            else -> {
                loadViaCoil(context, normalized)
            }
        } ?: return@withContext null

        val software = ensureSoftwareArgb8888(decoded) ?: return@withContext null
        val scaled = scaleDownIfNeeded(software, MAX_ARTWORK_LOAD_PX)
        SonataWidgetStateStore.writeCachedArtwork(context, cacheKey, scaled)
        scaled
    }

    private suspend fun loadViaCoil(context: Context, url: String): Bitmap? {
        return runCatching {
            val loader = SingletonImageLoader.get(context.applicationContext)
            val request = ImageRequest.Builder(context.applicationContext)
                .data(url)
                .size(MAX_ARTWORK_LOAD_PX, MAX_ARTWORK_LOAD_PX)
                .precision(Precision.INEXACT)
                .allowHardware(false)
                .build()
            val result = loader.execute(request)
            (result as? SuccessResult)?.image?.toBitmap()
        }.getOrNull()
    }

    private fun decodeFromContentUri(context: Context, uri: Uri): Bitmap? = runCatching {
        val resolver = context.applicationContext.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_ARTWORK_LOAD_PX)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }.getOrNull()

    private fun decodeFromFile(file: File): Bitmap? {
        if (!file.exists() || !file.isFile) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_ARTWORK_LOAD_PX)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull()
    }

    private fun computeSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        if (width <= 0 || height <= 0) return 1
        while (max(width, height) / (sample * 2) >= maxDim) {
            sample *= 2
        }
        return sample
    }

    private fun ensureSoftwareArgb8888(bitmap: Bitmap): Bitmap? {
        if (bitmap.isRecycled) return null
        if (bitmap.config == Bitmap.Config.ARGB_8888) return bitmap
        return runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
        val largest = max(bitmap.width, bitmap.height)
        if (largest <= maxDim) return bitmap
        val ratio = maxDim.toFloat() / largest.toFloat()
        val targetW = max(1, (bitmap.width * ratio).toInt())
        val targetH = max(1, (bitmap.height * ratio).toInt())
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    fun blurredArtwork(source: Bitmap): Bitmap {
        val tiny = Bitmap.createScaledBitmap(source, 28, 28, true)
        val blurred = boxBlurArgb(tiny, radius = 3, passes = 2)
        if (tiny !== source && tiny !== blurred) tiny.recycle()
        return blurred
    }

    private fun boxBlurArgb(source: Bitmap, radius: Int, passes: Int): Bitmap {
        val w = source.width
        val h = source.height
        if (w <= 0 || h <= 0 || radius <= 0) return source
        var pixels = IntArray(w * h)
        var scratch = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val window = radius * 2 + 1

        repeat(passes) {
            // Horizontal pass
            for (y in 0 until h) {
                val rowOffset = y * w
                for (x in 0 until w) {
                    var aSum = 0
                    var rSum = 0
                    var gSum = 0
                    var bSum = 0
                    for (dx in -radius..radius) {
                        val sx = (x + dx).coerceIn(0, w - 1)
                        val c = pixels[rowOffset + sx]
                        aSum += (c ushr 24) and 0xFF
                        rSum += (c ushr 16) and 0xFF
                        gSum += (c ushr 8) and 0xFF
                        bSum += c and 0xFF
                    }
                    scratch[rowOffset + x] = Color.argb(
                        aSum / window,
                        rSum / window,
                        gSum / window,
                        bSum / window,
                    )
                }
            }
            // Vertical pass
            for (x in 0 until w) {
                for (y in 0 until h) {
                    var aSum = 0
                    var rSum = 0
                    var gSum = 0
                    var bSum = 0
                    for (dy in -radius..radius) {
                        val sy = (y + dy).coerceIn(0, h - 1)
                        val c = scratch[sy * w + x]
                        aSum += (c ushr 24) and 0xFF
                        rSum += (c ushr 16) and 0xFF
                        gSum += (c ushr 8) and 0xFF
                        bSum += c and 0xFF
                    }
                    pixels[y * w + x] = Color.argb(
                        aSum / window,
                        rSum / window,
                        gSum / window,
                        bSum / window,
                    )
                }
            }
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, w, 0, 0, w, h)
        }
    }
}
