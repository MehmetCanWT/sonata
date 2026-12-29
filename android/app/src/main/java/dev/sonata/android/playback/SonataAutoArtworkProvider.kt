@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.core.content.ContextCompat
import dev.sonata.android.BuildConfig
import dev.sonata.android.R
import dev.sonata.android.data.SonataHttpClient
import dev.sonata.android.data.SonataThumbnailInterceptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Serves cover art to Android Auto browse lists over `content://` as opaque JPEGs,
 * converting PNG/WebP/alpha images so head units never render blank tiles or warning icons.
 *
 * Includes a bounded LRU disk cache (`cacheDir/auto_art`, capped at 64 MB) and `?or=ic_auto_*`
 * vector fallback tiles. Root tabs use transparent PNGs because the host tints their alpha masks.
 */
class SonataAutoArtworkProvider : ContentProvider() {

    private val httpClient by lazy {
        SonataHttpClient.derived(httpsOnly = false) {
            followRedirects(false)
            connectTimeout(10, TimeUnit.SECONDS)
            readTimeout(15, TimeUnit.SECONDS)
        }
    }
    private val writesSincePrune = AtomicInteger(0)

    override fun onCreate(): Boolean {
        context?.let { ctx ->
            Thread { pruneCacheIfNeeded(cacheDir(ctx)) }.start()
        }
        return true
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        val encoded = uri.lastPathSegment ?: return null
        if (uri.pathSegments.firstOrNull() == TAB_PATH) return serveFallbackTile(ctx, encoded, tab = true)
        val target = decodeTarget(encoded) ?: return null
        return runCatching { serveTarget(ctx, target) }.getOrNull()
            ?: (if (!target.startsWith(RES_PREFIX)) {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(ARTWORK_LOOKUP_MS) { SonataThumbnailInterceptor.preferredArtwork(target) }
                }?.let { runCatching { serveTarget(ctx, it) }.getOrNull() }
            } else null)
            ?: uri.getQueryParameter(FALLBACK_PARAM)?.let { fallback ->
                runCatching { serveFallbackTile(ctx, fallback) }.getOrNull()
            }
    }

    private fun serveTarget(ctx: Context, target: String): ParcelFileDescriptor? {
        if (target.startsWith(RES_PREFIX)) {
            return serveFallbackTile(ctx, target.removePrefix(RES_PREFIX))
        }
        if (target.startsWith("file:")) {
            val path = Uri.parse(target).path ?: return null
            val file = File(path)
            if (!file.exists() || !file.isFile) return null
            val canonical = file.canonicalPath
            val allowedRoots = listOf(
                File(ctx.filesDir, "covers"),
                File(ctx.filesDir, "artwork"),
                File(ctx.cacheDir, "widget_art"),
            )
            if (allowedRoots.none { canonical.startsWith(it.canonicalPath + File.separator) }) {
                return null
            }
            val key = "local:$canonical:${file.lastModified()}:${file.length()}"
            return cachedImage(ctx, key) { file.readBytes() }
        }
        if (target.startsWith(LOCAL_ALBUM_ART_PREFIX)) {
            val albumId = target.removePrefix(LOCAL_ALBUM_ART_PREFIX).toLongOrNull() ?: return null
            val artUri = Uri.parse("$LOCAL_ALBUM_ART_PREFIX$albumId")
            return cachedImage(ctx, "albumart:$albumId") {
                ctx.contentResolver.openInputStream(artUri)?.use { it.readBytes() }
            }
        }
        if (!isAllowedRemoteArtworkUrl(target)) return null
        return cachedImage(ctx, target) {
            val request = Request.Builder().url(target).build()
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body.bytes() else null
            }
        }
    }

    private fun serveFallbackTile(ctx: Context, name: String, tab: Boolean = false): ParcelFileDescriptor? {
        // Direct references keep the car icons in resource-shrunk release builds.
        val resId = when (name) {
            SonataAutoBrowser.ICON_HOME -> R.drawable.ic_auto_home
            SonataAutoBrowser.ICON_FORYOU -> R.drawable.ic_auto_foryou
            SonataAutoBrowser.ICON_LIBRARY -> R.drawable.ic_auto_library
            SonataAutoBrowser.ICON_RECENT -> R.drawable.ic_auto_recent
            SonataAutoBrowser.ICON_LIKED -> R.drawable.ic_auto_liked
            SonataAutoBrowser.ICON_DOWNLOADS -> R.drawable.ic_auto_downloads
            SonataAutoBrowser.ICON_LOCAL -> R.drawable.ic_auto_local
            SonataAutoBrowser.ICON_ALBUMS -> R.drawable.ic_auto_albums
            SonataAutoBrowser.ICON_ARTISTS -> R.drawable.ic_auto_artists
            SonataAutoBrowser.ICON_PLAYLIST -> R.drawable.ic_auto_playlist
            SonataAutoBrowser.ICON_SEARCH -> R.drawable.ic_auto_search
            SonataAutoBrowser.ICON_SHUFFLE -> R.drawable.ic_auto_shuffle
            SonataAutoBrowser.ICON_DJ -> R.drawable.ic_auto_dj
            else -> return null
        }
        return cachedImage(ctx, "$RES_PREFIX$name@v4@${BuildConfig.VERSION_CODE}", png = tab) {
            val drawable = ContextCompat.getDrawable(ctx, resId) ?: return@cachedImage null
            val bitmap = Bitmap.createBitmap(TILE_PX, TILE_PX, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                if (tab) {
                    drawable.mutate().setTint(Color.WHITE)
                    canvas.scale(1.22f, 1.22f, TILE_PX / 2f, TILE_PX / 2f)
                    drawable.setBounds(0, 0, TILE_PX, TILE_PX)
                    drawable.draw(canvas)
                } else {
                    val sizeF = TILE_PX.toFloat()
                    val baseColor = tileColorFor(name)
                    val topLeft = shiftColor(baseColor, +0.22f)
                    val bottomRight = shiftColor(baseColor, -0.24f)

                    // Diagonal rich gradient base.
                    canvas.drawRect(
                        0f,
                        0f,
                        sizeF,
                        sizeF,
                        Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            shader = LinearGradient(
                                0f, 0f, sizeF, sizeF,
                                topLeft, bottomRight,
                                Shader.TileMode.CLAMP,
                            )
                        },
                    )
                    // Soft upper-right white radial glow.
                    canvas.drawRect(
                        0f,
                        0f,
                        sizeF,
                        sizeF,
                        Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            shader = RadialGradient(
                                sizeF * 0.86f, sizeF * 0.14f, sizeF * 0.72f,
                                Color.argb(72, 255, 255, 255),
                                Color.TRANSPARENT,
                                Shader.TileMode.CLAMP,
                            )
                        },
                    )
                    // Soft dark bottom-left depth vignette.
                    canvas.drawRect(
                        0f,
                        0f,
                        sizeF,
                        sizeF,
                        Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            shader = RadialGradient(
                                sizeF * 0.08f, sizeF * 0.92f, sizeF * 0.65f,
                                Color.argb(72, 0, 0, 0),
                                Color.TRANSPARENT,
                                Shader.TileMode.CLAMP,
                            )
                        },
                    )
                    // Subtle concentric arc/circle accents.
                    val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = 3f
                        color = Color.argb(24, 255, 255, 255)
                    }
                    canvas.drawCircle(sizeF * 0.84f, sizeF * 0.16f, sizeF * 0.42f, arcPaint)
                    canvas.drawCircle(sizeF * 0.84f, sizeF * 0.16f, sizeF * 0.66f, arcPaint)
                    // Inner hairline border.
                    val borderInset = 10f
                    canvas.drawRoundRect(
                        RectF(borderInset, borderInset, sizeF - borderInset, sizeF - borderInset),
                        18f,
                        18f,
                        Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.STROKE
                            strokeWidth = 1.5f
                            color = Color.argb(38, 255, 255, 255)
                        },
                    )
                    // Centered white vector icon (~56% of tile size) with subtle +3f y dark shadow.
                    val iconSize = (TILE_PX * 0.56f).toInt()
                    val left = (TILE_PX - iconSize) / 2
                    val top = (TILE_PX - iconSize) / 2
                    val icon = drawable.mutate()
                    icon.setBounds(left, top, left + iconSize, top + iconSize)
                    canvas.save()
                    canvas.translate(0f, 3f)
                    icon.setTint(Color.argb(64, 0, 0, 0))
                    icon.draw(canvas)
                    canvas.restore()
                    icon.setTint(Color.WHITE)
                    icon.draw(canvas)
                }
                ByteArrayOutputStream().use { out ->
                    val format = if (tab) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                    bitmap.compress(format, 92, out)
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    private fun cachedImage(
        ctx: Context,
        key: String,
        png: Boolean = false,
        producer: () -> ByteArray?,
    ): ParcelFileDescriptor? {
        val dir = cacheDir(ctx)
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("$CACHE_VERSION:$key".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val file = File(dir, if (png) "$digest.png" else "$digest.jpg")
        if (!file.exists()) {
            val raw = producer() ?: return null
            val bytes = if (png) raw else toOpaqueJpeg(raw) ?: return null
            val tmp = File(dir, "${file.name}.${Thread.currentThread().id}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                tmp.delete()
                if (!file.exists()) return null
            }
            if (writesSincePrune.incrementAndGet() >= PRUNE_EVERY_WRITES) {
                writesSincePrune.set(0)
                pruneCacheIfNeeded(dir)
            }
        } else {
            dev.sonata.android.data.runCatchingUnit { file.setLastModified(System.currentTimeMillis()) }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun cacheDir(ctx: Context): File = File(ctx.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }

    override fun getType(uri: Uri): String =
        if (uri.pathSegments.firstOrNull() == TAB_PATH) "image/png" else "image/jpeg"
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0

    companion object {
        const val RES_PREFIX = "res:"
        internal const val TAB_PREFIX = "res:tab/"
        private const val TAB_PATH = "tab-v2"

        internal fun tabUri(name: String): Uri =
            Uri.parse("content://${authority()}/$TAB_PATH/$name")

        const val FALLBACK_PARAM = "or"
        const val LOCAL_ALBUM_ART_PREFIX = "content://media/external/audio/albumart/"
        private const val CACHE_DIR_NAME = "auto_art"
        private const val CACHE_VERSION = "v2-square"
        private const val MAX_CACHE_BYTES = 64L * 1024L * 1024L
        private const val PRUNE_EVERY_WRITES = 24
        private const val ARTWORK_LOOKUP_MS = 1_200L
        private const val TILE_PX = 288

        private val ALLOWED_HOST_SUFFIXES = listOf(
            "googleusercontent.com",
            "ggpht.com",
            "ytimg.com",
            "gstatic.com",
            "saavncdn.com",
            "jiosaavn.com",
            "dzcdn.net",
            "resources.tidal.com",
            "qobuz.com",
            "mzstatic.com",
        )

        fun authority(): String = "${BuildConfig.APPLICATION_ID}.autoartwork"

        fun contentUri(targetUrl: String, fallbackIcon: String? = null): Uri {
            val base = Uri.parse(contentUriString(targetUrl))
            return if (!fallbackIcon.isNullOrBlank()) {
                base.buildUpon().appendQueryParameter(FALLBACK_PARAM, fallbackIcon).build()
            } else {
                base
            }
        }

        internal fun contentUriString(targetUrl: String): String {
            val encoded = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(targetUrl.toByteArray(Charsets.UTF_8))
            // Keep old negative icon-cache entries on the host from hiding updated resources.
            val path = if (targetUrl.startsWith(RES_PREFIX)) "icon-v4/" else ""
            return "content://${authority()}/$path$encoded"
        }

        private fun shiftColor(color: Int, delta: Float): Int {
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            return if (delta >= 0f) {
                Color.rgb(
                    (r + ((255 - r) * delta).toInt()).coerceIn(0, 255),
                    (g + ((255 - g) * delta).toInt()).coerceIn(0, 255),
                    (b + ((255 - b) * delta).toInt()).coerceIn(0, 255),
                )
            } else {
                val factor = (1f + delta).coerceIn(0f, 1f)
                Color.rgb(
                    (r * factor).toInt().coerceIn(0, 255),
                    (g * factor).toInt().coerceIn(0, 255),
                    (b * factor).toInt().coerceIn(0, 255),
                )
            }
        }

        internal fun tileColorFor(name: String): Int = when (name) {
            SonataAutoBrowser.ICON_HOME -> 0xFF2F6FDE.toInt()
            SonataAutoBrowser.ICON_FORYOU -> 0xFF7B45C9.toInt()
            SonataAutoBrowser.ICON_RECENT -> 0xFFC2701C.toInt()
            SonataAutoBrowser.ICON_LIBRARY -> 0xFF1F8A8A.toInt()
            SonataAutoBrowser.ICON_LIKED -> 0xFFD6336C.toInt()
            SonataAutoBrowser.ICON_DOWNLOADS -> 0xFF1E8E5A.toInt()
            SonataAutoBrowser.ICON_LOCAL -> 0xFF8A6A2F.toInt()
            SonataAutoBrowser.ICON_ALBUMS -> 0xFF6D4C9E.toInt()
            SonataAutoBrowser.ICON_ARTISTS -> 0xFFB84A62.toInt()
            SonataAutoBrowser.ICON_PLAYLIST -> 0xFF3A4A5C.toInt()
            SonataAutoBrowser.ICON_SEARCH -> 0xFF2F6FD6.toInt()
            SonataAutoBrowser.ICON_SHUFFLE -> 0xFF5B3DD6.toInt()
            SonataAutoBrowser.ICON_DJ -> 0xFF1F6FD6.toInt()
            else -> 0xFF3A4A5C.toInt()
        }

        internal fun decodeTarget(encoded: String): String? = runCatching {
            String(
                Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
                Charsets.UTF_8,
            ).takeIf { it.isNotBlank() }
        }.getOrNull()

        internal fun isAllowedRemoteArtworkUrl(url: String): Boolean {
            if (!url.startsWith("https://")) return false
            val parsed = runCatching { java.net.URI(url) }.getOrNull() ?: return false
            val host = parsed.host?.lowercase() ?: return false
            if (ALLOWED_HOST_SUFFIXES.any { suffix -> host == suffix || host.endsWith(".$suffix") }) {
                return true
            }
            val path = parsed.path.orEmpty()
            return (host == "music.youtube.com" || host == "www.youtube.com") &&
                path.startsWith("/image/")
        }

        internal fun isJpegBytes(bytes: ByteArray): Boolean =
            bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()

        internal fun toOpaqueJpeg(bytes: ByteArray): ByteArray? {
            val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            return try {
                val side = max(src.width, src.height)
                if (side <= 0) return null
                val edge = if (src.width > 0 && src.height > 0) {
                    src.getPixel(src.width / 2, minOf(1, src.height - 1))
                } else {
                    0xFF121212.toInt()
                }
                val background = if (Color.alpha(edge) == 255) edge else 0xFF121212.toInt()
                val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(out)
                    canvas.apply {
                        drawColor(background)
                        val inset = side * 0.06f
                        val scale = min(
                            (side - inset * 2f) / src.width.toFloat(),
                            (side - inset * 2f) / src.height.toFloat(),
                        )
                        val width = src.width * scale
                        val height = src.height * scale
                        val left = (side - width) / 2f
                        val top = (side - height) / 2f
                        drawBitmap(src, null, RectF(left, top, left + width, top + height), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                    }
                    ByteArrayOutputStream().use { stream ->
                        out.compress(Bitmap.CompressFormat.JPEG, 92, stream)
                        stream.toByteArray()
                    }
                } finally {
                    out.recycle()
                }
            } finally {
                src.recycle()
            }
        }

        internal fun pruneCacheIfNeeded(dir: File, maxBytes: Long = MAX_CACHE_BYTES) {
            val files = dir.listFiles()?.filter { it.isFile && (it.extension == "jpg" || it.extension == "png") } ?: return
            var total = files.sumOf { it.length() }
            if (total <= maxBytes) return
            val oldestFirst = files.sortedBy { it.lastModified() }
            for (file in oldestFirst) {
                if (total <= maxBytes) break
                val size = file.length()
                if (file.delete()) total -= size
            }
        }
    }
}
