package dev.sonata.android.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.sonata_android.AndroidMotionMedia
import uniffi.sonata_android.AndroidTrack
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Resolved animated album artwork (looping video clip) for a track.
 */
data class CanvasMedia(
    val url: String,
    val fallbackUrl: String? = null,
    val portraitUrl: String? = null,
    val isHls: Boolean = false,
    val source: String,
)

internal fun AndroidMotionMedia.toCanvasMedia(): CanvasMedia = CanvasMedia(
    url = url,
    fallbackUrl = fallbackUrl,
    portraitUrl = portraitUrl,
    isHls = isHls,
    source = source,
)

/**
 * Android platform cache and lookup coordinator for animated album artwork.
 *
 * Remote discovery (Apple Music AMP/HTML, Tidal, Community Canvas) is owned exclusively by
 * `sonata-core::motion::resolve_motion_media` via [MediaStreamGateway]. This object keeps only
 * the bounded in-memory LRU cache (including negative-cache upgrade semantics) and locale metadata.
 */
object CanvasResolver {
    private const val MAX_CACHE_ENTRIES = 64
    // Offline lookups can return null and CDN playlists can expire during long car sessions.
    private val missLifetime = TimeUnit.MINUTES.toNanos(1)
    private val clipLifetime = TimeUnit.MINUTES.toNanos(30)

    private data class CacheEntry(
        val media: CanvasMedia?,
        val resolvedWithAlbum: Boolean,
        val createdAt: Long = System.nanoTime(),
    ) {
        fun fresh(): Boolean = System.nanoTime() - createdAt < if (media == null) missLifetime else clipLifetime
    }

    private data class KeyLock(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0,
    )

    private val keyLocks = HashMap<String, KeyLock>()
    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private suspend fun <T> withKeyLock(key: String, block: suspend () -> T): T {
        val entry = synchronized(keyLocks) {
            keyLocks.getOrPut(key) { KeyLock() }.also { it.waiters += 1 }
        }
        try {
            return entry.mutex.withLock { block() }
        } finally {
            synchronized(keyLocks) {
                entry.waiters -= 1
                if (entry.waiters <= 0 && keyLocks[key] === entry) {
                    keyLocks.remove(key)
                }
            }
        }
    }

    @Volatile
    private var attachedGateway: MediaStreamGateway? = null

    private val storefront: String by lazy {
        Locale.getDefault().country
            .takeIf { it.length == 2 }
            ?.lowercase(Locale.ROOT)
            ?: "us"
    }

    private val tidalCountry: String by lazy {
        Locale.getDefault().country
            .takeIf { it.length == 2 }
            ?.uppercase(Locale.ROOT)
            ?: "US"
    }

    fun attachGateway(gateway: MediaStreamGateway) {
        attachedGateway = gateway
    }

    fun detachGateway(gateway: MediaStreamGateway? = null) {
        if (gateway == null || attachedGateway === gateway) {
            attachedGateway = null
        }
    }

    internal fun clearCache() {
        synchronized(cache) { cache.clear() }
    }

    internal fun clearCacheForTest() = clearCache()

    /**
     * Returns an already-cached [CanvasMedia] for [videoId] without hitting the network.
     */
    fun cached(videoId: String): CanvasMedia? {
        if (videoId.isBlank()) return null
        return synchronized(cache) { cache[videoId]?.takeIf { it.fresh() }?.media }
    }

    /**
     * Resolves an animated artwork clip for the given track metadata via `sonata-core`.
     * Propagates [CancellationException] immediately; returns `null` when no verified clip is found.
     */
    suspend fun resolve(
        videoId: String,
        title: String,
        artist: String,
        album: String? = null,
        gateway: MediaStreamGateway? = null,
    ): CanvasMedia? {
        val trimmedTitle = title.trim()
        val trimmedArtist = artist.trim()
        val trimmedAlbum = album?.trim().orEmpty()
        if (trimmedTitle.isBlank() || trimmedArtist.isBlank()) return null

        val activeGateway = gateway ?: attachedGateway ?: return null
        val cacheKey = videoId.ifBlank {
            "${trimmedTitle.lowercase(Locale.ROOT)}|${trimmedArtist.lowercase(Locale.ROOT)}"
        }
        val hasAlbum = trimmedAlbum.isNotBlank()

        return withKeyLock(cacheKey) {
            synchronized(cache) {
                val existing = cache[cacheKey]
                if (existing != null && existing.fresh() && (existing.media != null || existing.resolvedWithAlbum || !hasAlbum)) {
                    return@withKeyLock existing.media
                }
            }

            val queryTrack = AndroidTrack(
                id = videoId,
                title = trimmedTitle,
                artist = trimmedArtist,
                album = trimmedAlbum,
                durationSecs = null,
                thumbnailUrl = null,
                liked = false,
                albumId = null,
                isExplicit = false,
            )

            val found = try {
                activeGateway
                    .resolveMotionMedia(
                        track = queryTrack,
                        storefront = storefront,
                        countryCode = tidalCountry,
                    )
                    ?.toCanvasMedia()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                dev.sonata.android.data.runCatchingUnit {
                    Log.w("SonataCanvas", "Motion discovery failed: ${err.javaClass.simpleName}")
                }
                return@withKeyLock null
            }

            synchronized(cache) {
                cache[cacheKey] = CacheEntry(media = found, resolvedWithAlbum = hasAlbum)
            }
            found
        }
    }
}
