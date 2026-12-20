package dev.sonata.android.playback

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.IOException
import dev.sonata.android.data.SonataThumbnailInterceptor

/**
 * MediaSession artwork loader backed by Coil 3 so cached and offline covers work across
 * Android Auto, notifications, lock screen, and Wear OS, with safe dimension capping
 * and fresh bitmap copies to avoid recycled-bitmap crashes on OEM ROMs.
 */
@UnstableApi
class SonataCoilBitmapLoader(
    private val context: Context,
    private val scope: CoroutineScope,
) : BitmapLoader {

    private val limit: Int by lazy { systemCoverLimit() }

    override fun supportsMimeType(mimeType: String): Boolean = mimeType.startsWith("image/")

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
        val decoded = BitmapFactory.decodeByteArray(data, 0, data.size)
            ?: return Futures.immediateFailedFuture(IllegalArgumentException("Could not decode session cover"))
        return Futures.immediateFuture(fitted(decoded, limit))
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val future = SettableFuture.create<Bitmap>()
        scope.launch {
            try {
                val original = uri.toString()
                val preferred = SonataThumbnailInterceptor.preferredArtwork(original)
                val request = ImageRequest.Builder(context)
                    .data(preferred ?: original)
                    .size(limit)
                    .allowHardware(false)
                    .build()
                val loader = SingletonImageLoader.get(context)
                val result = loader.execute(request) as? SuccessResult
                    ?: preferred?.let { loader.execute(request.newBuilder().data(original).build()) as? SuccessResult }
                    ?: throw IOException("Could not load session cover")
                val copy = sessionCopy(result.image.toBitmap(), limit)
                future.set(copy)
            } catch (e: CancellationException) {
                future.cancel(false)
            } catch (t: Throwable) {
                future.setException(t)
            }
        }
        return future
    }

    companion object {
        private const val MAX_SIZE_PX = 544

        fun forSession(inner: BitmapLoader): BitmapLoader = FreshCoverBitmapLoader(inner)

        fun systemCoverLimit(): Int {
            val res = Resources.getSystem()
            val id = res.getIdentifier("config_mediaMetadataBitmapMaxSize", "dimen", "android")
            val px = if (id != 0) runCatching { res.getDimensionPixelSize(id) }.getOrDefault(0) else 0
            return if (px > 0) minOf(MAX_SIZE_PX, px) else MAX_SIZE_PX
        }

        private fun fitted(bitmap: Bitmap, maxSide: Int): Bitmap {
            val side = maxOf(bitmap.width, bitmap.height)
            if (side <= maxSide) return bitmap
            val scale = maxSide.toFloat() / side.toFloat()
            val scaled = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true,
            )
            if (scaled !== bitmap) bitmap.recycle()
            return scaled
        }

        fun sessionCopy(cached: Bitmap, maxSide: Int = Int.MAX_VALUE): Bitmap {
            if (cached.isRecycled) throw IOException("Session cover bitmap was already recycled")
            val side = maxOf(cached.width, cached.height)
            if (side > maxSide) {
                val scale = maxSide.toFloat() / side.toFloat()
                return Bitmap.createScaledBitmap(
                    cached,
                    (cached.width * scale).toInt().coerceAtLeast(1),
                    (cached.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            }
            return cached.copy(cached.config ?: Bitmap.Config.ARGB_8888, false)
                ?: throw IOException("Could not copy session cover bitmap")
        }
    }
}

/**
 * Caches the most recent cover load while returning an independent bitmap copy to every
 * caller so one consumer recycling or cancelling never corrupts or crashes others.
 */
@UnstableApi
class FreshCoverBitmapLoader(private val inner: BitmapLoader) : BitmapLoader {
    private var lastKey: Any? = null
    private var lastFuture: ListenableFuture<Bitmap>? = null

    override fun supportsMimeType(mimeType: String): Boolean = inner.supportsMimeType(mimeType)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> =
        fresh(BytesKey(data)) { inner.decodeBitmap(data) }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> =
        fresh(uri) { inner.loadBitmap(uri) }

    @Synchronized
    private fun fresh(key: Any, load: () -> ListenableFuture<Bitmap>): ListenableFuture<Bitmap> {
        var existing = lastFuture.takeIf { key == lastKey }
        if (existing != null && existing.isDone) {
            val bmp = runCatching { Futures.getDone(existing) }.getOrNull()
            if (bmp == null || bmp.isRecycled) existing = null
        }
        val active = existing ?: load().also {
            lastKey = key
            lastFuture = it
        }
        return Futures.transform(
            Futures.nonCancellationPropagating(active),
            { SonataCoilBitmapLoader.sessionCopy(it) },
            MoreExecutors.directExecutor(),
        )
    }

    private class BytesKey(val data: ByteArray) {
        private val hash = data.contentHashCode()
        override fun equals(other: Any?): Boolean = other is BytesKey && other.data.contentEquals(data)
        override fun hashCode(): Int = hash
    }
}
